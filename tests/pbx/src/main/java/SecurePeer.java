import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.*;

import static java.nio.charset.StandardCharsets.US_ASCII;

/**
 * Single-dialog emulator fixture. Only TLS and authenticated PCMU are accepted.
 * The SDP address is never used for sending. No caller audio is decrypted or logged.
 * java tests/pbx/src/main/java/SecurePeer.java --self-test runs without sockets.
 */
public final class SecurePeer {
    private static final int PORT = 15090;
    private static final String GUEST = "10.0.2.2";
    private static final String CONTACT = "<sip:9010@" + GUEST + ":" + PORT + ";transport=tls>";
    private static final String SUITE = "AES_CM_128_HMAC_SHA1_80";
    private static final String TAG = "fixture9010";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static byte[] randomKey() {
        byte[] key = new byte[30];
        RANDOM.nextBytes(key);
        return key;
    }

    // RFC 3711 §§4.1.1, 4.2.1 and 4.3.1. Test-only, kdr=0, no MKI, no reordering needed.
    private static final class Srtp {
        private static final int TAG_BYTES = 10;
        private final SecretKeySpec encryption;
        private final byte[] salt;
        private final Mac auth;
        private final Cipher aes = Cipher.getInstance("AES/CTR/NoPadding");
        private final Map<Integer, Long> highest = new HashMap<>();

        Srtp(byte[] master) throws GeneralSecurityException {
            check(master.length == 30, "Bad SDES key length");
            encryption = new SecretKeySpec(derive(master, 0, 16), "AES");
            auth = Mac.getInstance("HmacSHA1");
            auth.init(new SecretKeySpec(derive(master, 1, 20), "HmacSHA1"));
            salt = derive(master, 2, 14);
        }

        static byte[] derive(byte[] master, int label, int count) throws GeneralSecurityException {
            byte[] iv = Arrays.copyOfRange(master, 16, 32);
            iv[7] ^= (byte) label;
            Cipher prf = Cipher.getInstance("AES/CTR/NoPadding");
            prf.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(master, 0, 16, "AES"), new IvParameterSpec(iv));
            return prf.doFinal(new byte[count]);
        }

        private byte[] tag(byte[] packet, int size, long index) {
            auth.update(packet, 0, size);
            auth.update(ByteBuffer.allocate(4).putInt((int) (index >>> 16)).array());
            return Arrays.copyOf(auth.doFinal(), TAG_BYTES);
        }

        // Only the locally synthesized 12-byte-header RTP template is ever encrypted.
        byte[] protect(byte[] rtp, long index) throws GeneralSecurityException {
            byte[] iv = Arrays.copyOf(salt, 16);
            for (int i = 0; i < 4; i++) iv[4 + i] ^= rtp[8 + i];
            for (int i = 0; i < 6; i++) iv[13 - i] ^= (byte) (index >>> (8 * i));
            aes.init(Cipher.ENCRYPT_MODE, encryption, new IvParameterSpec(iv));
            byte[] packet = Arrays.copyOf(rtp, rtp.length + TAG_BYTES);
            aes.doFinal(rtp, 12, rtp.length - 12, packet, 12);
            System.arraycopy(tag(packet, rtp.length, index), 0, packet, rtp.length, TAG_BYTES);
            return packet;
        }

        boolean accept(byte[] packet) {
            int end = packet.length - TAG_BYTES;
            if (end <= 12 || (packet[0] & 0xc0) != 0x80 || (packet[1] & 127) != 0) return false;
            ByteBuffer header = ByteBuffer.wrap(packet);
            int offset = 12 + 4 * (packet[0] & 15);
            if ((packet[0] & 16) != 0) {
                if (offset + 4 > end) return false;
                offset += 4 + 4 * Short.toUnsignedInt(header.getShort(offset + 2));
            }
            if (offset >= end) return false;
            int source = header.getInt(8);
            int seq = Short.toUnsignedInt(header.getShort(2));
            long last = highest.getOrDefault(source, -1L);
            long index = seq;
            if (last >= 0) {
                index |= last & ~0xffffL;
                if (index < last - 32768) index += 65536;
                else if (index > last + 32768) index -= 65536;
            }
            if (index <= last || !MessageDigest.isEqual(tag(packet, end, index),
                    Arrays.copyOfRange(packet, end, packet.length))) return false;
            highest.put(source, index);
            return true;
        }
    }

    private static byte[] tone(int source, long index) {
        // One 20 ms, 1 kHz PCMU frame, generated independently of microphone input.
        int[] wave = {255, 177, 170, 177, 255, 49, 42, 49};
        ByteBuffer rtp = ByteBuffer.allocate(172);
        rtp.putShort((short) 0x8000).putShort((short) index).putInt((int) (160 * index)).putInt(source);
        for (int i = 0; i < 160; i++) rtp.put((byte) wave[i % wave.length]);
        return rtp.array();
    }

    // Bounded byte framing, including coalesced requests and CRLF keepalives on reused TLS flows.
    private static final class Request {
        private final Map<String, String> fields = new HashMap<>();
        private String method, uri, body;
        private long cseq;

        private static String line(InputStream input) throws IOException {
            var data = new ByteArrayOutputStream();
            for (int b; (b = input.read()) != -1;) {
                if (b == '\n') return data.toString(US_ASCII).strip();
                if (data.size() >= 4096) throw new IOException("Line too long");
                data.write(b);
            }
            throw new EOFException();
        }

        static Request read(InputStream input, OutputStream output) throws IOException {
            Request req = new Request();
            String first = line(input);
            while (first.isEmpty()) {
                first = line(input);
                if (first.isEmpty()) {
                    output.write("\r\n".getBytes(US_ASCII));
                    output.flush();
                    first = line(input);
                }
            }
            String[] parts = first.split(" +", 3);
            check(parts.length == 3 && parts[2].equals("SIP/2.0"), "Malformed request line");
            req.method = parts[0];
            req.uri = parts[1];
            for (int count = 0; ; count++) {
                String header = line(input);
                if (header.isEmpty()) break;
                int colon = header.indexOf(':');
                check(colon > 0 && count < 96, "Malformed request headers");
                String key = header.substring(0, colon).toLowerCase(Locale.ROOT).trim();
                String name = switch (key) {
                    case "i" -> "call-id";
                    case "l" -> "content-length";
                    case "v" -> "via";
                    case "t" -> "to";
                    case "f" -> "from";
                    case "m" -> "contact";
                    case "authorization", "proxy-authorization" -> throw new AssertionError("Unexpected credentials");
                    default -> key;
                };
                req.fields.putIfAbsent(name, header.substring(colon + 1).trim());
            }
            int length = Integer.parseInt(req.fields.getOrDefault("content-length", "0"));
            check(length >= 0 && length <= 32768, "Invalid body size");
            byte[] body = input.readNBytes(length);
            if (body.length != length) throw new EOFException();
            req.body = new String(body, US_ASCII);
            String[] seq = req.get("cseq").split("\\s+", 2);
            check(seq.length == 2 && seq[1].equals(req.method), "Unexpected CSeq method");
            req.cseq = Long.parseLong(seq[0]);
            return req;
        }

        String get(String name) {
            String value = fields.get(name);
            check(value != null && !value.isBlank(), "Missing SIP header");
            return value;
        }

        String tag(String name) {
            var matcher = Pattern.compile("(?i);\\s*tag=([^;\\s]+)").matcher(get(name));
            return matcher.find() ? matcher.group(1) : "";
        }

        void ok(OutputStream output, String extra, String sdp) throws IOException {
            String response = "SIP/2.0 200 OK\r\nVia: " + get("via") +
                "\r\nFrom: " + get("from") + "\r\nTo: " + get("to") +
                (tag("to").isEmpty() ? ";tag=" + TAG : "") +
                "\r\nCall-ID: " + get("call-id") + "\r\nCSeq: " + get("cseq") + "\r\n" + extra +
                (sdp.isEmpty() ? "" : "Content-Type: application/sdp\r\n") +
                "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp;
            output.write(response.getBytes(US_ASCII));
            output.flush();
        }
    }

    private static final class Dialog {
        private static final Pattern CRYPTO = Pattern.compile(
            "a=crypto:(\\d{1,9})\\s+" + SUITE + "\\s+inline:([a-zA-Z0-9+/]{40})(?:\\|(?:2\\^)?\\d+)?");
        private final int audioPort, rtcpPort;
        private final boolean verbose;
        private final byte[] sendMaster = randomKey();
        private final Srtp sender = new Srtp(sendMaster);
        private final int source = RANDOM.nextInt();
        private long index = RANDOM.nextInt(0x4000);
        private byte[] receiveMaster;
        private Srtp receiver;
        private String id, remoteTag, answer;
        private long cseq = -1;
        private int initialFlow, activeFlow, offers, packets;
        private boolean ack, initialMedia;
        private final Set<Integer> registrations = new HashSet<>();
        private final Set<Integer> recoveries = new HashSet<>();
        private volatile boolean ended;

        Dialog(int audioPort, int rtcpPort, boolean verbose) throws GeneralSecurityException {
            this.audioPort = audioPort;
            this.rtcpPort = rtcpPort;
            this.verbose = verbose;
        }

        private void report(String status) {
            if (verbose) System.out.println(status);
        }

        private String negotiate(String offer) throws GeneralSecurityException {
            String profile = null;
            for (String line : offer.lines().map(String::strip).toList()) {
                if (line.startsWith("m=")) {
                    String[] audio = line.split("\\s+");
                    check(audio.length >= 4 && audio[0].equals("m=audio") && !audio[1].equals("0") &&
                          (audio[2].equals("RTP/SAVP") || audio[2].equals("RTP/SAVPF")) &&
                          Arrays.asList(audio).subList(3, audio.length).contains("0"),
                          "Expected a mandatory SRTP offer with PCMU");
                    profile = audio[2];
                }
                var crypto = CRYPTO.matcher(line);
                if (profile == null || !crypto.matches()) continue;
                byte[] key = Base64.getDecoder().decode(crypto.group(2));
                if (!Arrays.equals(receiveMaster, key)) {
                    receiveMaster = key;
                    receiver = new Srtp(key);
                }
                return "v=0\r\no=fixture 9010 " + (offers + 1) + " IN IP4 " + GUEST +
                    "\r\ns=local\r\nc=IN IP4 " + GUEST + "\r\nt=0 0\r\nm=audio " + audioPort +
                    " " + profile + " 0\r\na=rtpmap:0 PCMU/8000\r\na=ptime:20\r\na=rtcp:" + rtcpPort +
                    "\r\na=crypto:" + crypto.group(1) + " " + SUITE + " inline:" +
                    Base64.getEncoder().encodeToString(sendMaster) + "\r\na=sendrecv\r\n";
            }
            throw new AssertionError("Missing supported SDES crypto line");
        }

        synchronized void process(int flow, Request req, OutputStream output) throws Exception {
            if (req.method.equals("REGISTER")) {
                String contact = req.fields.getOrDefault("contact", "");
                boolean remove = "0".equals(req.fields.get("expires")) ||
                    contact.matches("(?i).*;expires=0(?:;.*)?") || contact.equals("*");
                int ttl = remove ? 0 : 120;
                String echo = contact.isEmpty() || contact.equals("*") ? "" :
                    "Contact: " + contact.replaceAll("(?i);expires=\\d+", "") + ";expires=" + ttl + "\r\n";
                req.ok(output, echo + "Expires: " + ttl + "\r\n", "");
                if (!remove && !contact.isEmpty() && registrations.add(flow)) report("Registration flow=" + flow);
                return;
            }
            if (req.method.equals("OPTIONS")) {
                req.ok(output, "Allow: REGISTER, INVITE, ACK, BYE, OPTIONS\r\n", "");
                return;
            }
            boolean initial = id == null;
            if (initial) {
                check(req.method.equals("INVITE") && req.uri.matches("(?i)sips?:9010@10\\.0\\.2\\.2(?::15090)?(?:;.*)?"),
                    "Expected initial local call to test extension");
                id = req.get("call-id");
                remoteTag = req.tag("from");
                check(!remoteTag.isEmpty() && req.tag("to").isEmpty(), "Bad initial dialog tags");
                initialFlow = flow;
            } else {
                check(id.equals(req.get("call-id")) && remoteTag.equals(req.tag("from")) &&
                    (TAG.equals(req.tag("to")) || (req.method.equals("INVITE") && req.cseq == cseq &&
                    offers == 1 && req.tag("to").isEmpty())), "Unexpected dialog identity");
            }
            switch (req.method) {
                case "INVITE" -> {
                    check(!ended && req.cseq >= cseq, "Out-of-order INVITE");
                    if (req.cseq != cseq) {
                        answer = negotiate(req.body);
                        activeFlow = flow;
                        cseq = req.cseq;
                        ack = false;
                        offers++;
                        report((initial ? "Initial offer" : "Refresh " + (offers - 1)) + " flow=" + flow);
                    }
                    req.ok(output, "Contact: " + CONTACT + "\r\n", answer);
                }
                case "ACK" -> {
                    if (req.cseq == cseq) ack = true;
                }
                case "BYE" -> {
                    check(req.cseq > cseq, "Out-of-order BYE");
                    req.ok(output, "", "");
                    report("BYE 200 flow=" + flow);
                    ended = true;
                }
                default -> throw new AssertionError("Unexpected SIP method");
            }
        }

        // An offer only counts once its ACK and an authenticated, fresh PCMU packet have arrived.
        synchronized byte[] reply(byte[] packet) throws GeneralSecurityException {
            if (ended || receiver == null || !receiver.accept(packet)) return null;
            byte[] frame = sender.protect(tone(source, index), index);
            index++;
            packets++;
            if (ack) {
                if (offers == 1) initialMedia = true;
                else if (activeFlow != initialFlow && recoveries.add(activeFlow)) {
                    report("Authenticated media after handover " + recoveries.size() + " flow=" + activeFlow);
                }
            }
            return frame;
        }

        synchronized void verify() {
            check(!registrations.isEmpty(), "No successful registration");
            check(initialMedia, "No authenticated initial PCMU");
            check(offers >= 4 && recoveries.size() >= 3, "Expected three recoveries on new TLS flows");
            check(ended && ack, "Missing final ACK or BYE");
            report("PASS TLS handover recoveries=" + recoveries.size() +
                " registrationFlows=" + registrations.size() + " authenticatedPackets=" + packets + " BYE=200");
        }
    }

    private static SSLServerSocket listen(Path store, InetAddress local) throws Exception {
        char[] secret = Objects.requireNonNull(System.getenv("TELESIP_PEER_PASSWORD")).toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(store)) {
            keys.load(input, secret);
        }
        var manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        manager.init(keys, secret);
        Arrays.fill(secret, '\0');
        var tls = SSLContext.getInstance("TLS");
        tls.init(manager.getKeyManagers(), null, RANDOM);
        var listener = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(PORT, 12, local);
        listener.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
        listener.setSoTimeout(250);
        return listener;
    }

    private static volatile boolean failed;

    // Never include exception messages from parsers, sockets or crypto providers in fixture logs.
    private static void fail(Throwable problem) {
        String reason = problem instanceof AssertionError ? problem.getMessage() : problem.getClass().getSimpleName();
        System.err.println("FAIL " + reason);
        failed = true;
    }

    private static void signal(SSLSocket connection, int flow, Dialog dialog) {
        try (connection) {
            connection.setSoTimeout(15000);
            connection.startHandshake();
            connection.setSoTimeout(300000);
            var input = new BufferedInputStream(connection.getInputStream());
            var output = connection.getOutputStream();
            while (!failed) dialog.process(flow, Request.read(input, output), output);
        } catch (EOFException | SocketException | SSLException | SocketTimeoutException expectedOnHandover) {
            // A network change may abandon a TLS flow even in the middle of a transaction.
        } catch (Exception | AssertionError failure) {
            fail(failure);
        }
    }

    private static void audio(DatagramSocket socket, InetAddress local, Dialog dialog) {
        try {
            byte[] bytes = new byte[2048];
            while (!dialog.ended && !failed) {
                DatagramPacket packet = new DatagramPacket(bytes, bytes.length);
                socket.receive(packet);
                if (!local.equals(packet.getAddress())) continue;
                byte[] reply = dialog.reply(Arrays.copyOf(bytes, packet.getLength()));
                if (reply != null) socket.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
            }
        } catch (Exception | AssertionError failure) {
            if (!socket.isClosed()) fail(failure);
        }
    }

    private static void run(Path store) throws Exception {
        InetAddress local = InetAddress.getByName("127.0.0.1");
        try (SSLServerSocket listener = listen(store, local);
             DatagramSocket rtp = new DatagramSocket(0, local);
             DatagramSocket rtcp = new DatagramSocket(0, local)) {
            Dialog dialog = new Dialog(rtp.getLocalPort(), rtcp.getLocalPort(), true);
            Thread.startVirtualThread(() -> audio(rtp, local, dialog));
            System.out.println("Ready TLS loopback " + PORT);
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
            int next = 0;
            while (!failed && !dialog.ended && System.nanoTime() < deadline) {
                try {
                    SSLSocket socket = (SSLSocket) listener.accept();
                    if (!local.equals(socket.getInetAddress())) { socket.close(); continue; }
                    int id = ++next;
                    Thread.startVirtualThread(() -> signal(socket, id, dialog));
                } catch (SocketTimeoutException waiting) { /* recheck deadline */ }
            }
            if (!failed) {
                // Leave the final flow open briefly for account teardown.
                Thread.sleep(1500);
                dialog.verify();
            }
        }
    }

    private static String exchange(Dialog dialog, int flow, String method, int seq, String sdp) throws Exception {
        boolean tagged = !method.equals("REGISTER") && (seq > 10 || method.equals("ACK"));
        String message = "\r\n\r\n" + method + " sip:9010@10.0.2.2:15090;transport=tls SIP/2.0\r\n" +
            "Via: SIP/2.0/TLS 10.0.2.15:5061;branch=z9hG4bK-test\r\n" +
            "From: <sip:lab@10.0.2.2>;tag=client\r\nTo: <sip:9010@10.0.2.2>" +
            (tagged ? ";tag=" + TAG : "") + "\r\nCall-ID: fixture\r\nCSeq: " + seq + " " + method +
            "\r\nContact: <sip:lab@10.0.2.15;transport=tls>\r\nContent-Length: " + sdp.length() + "\r\n\r\n" + sdp;
        var input = new ByteArrayInputStream(message.getBytes(US_ASCII));
        var output = new ByteArrayOutputStream();
        dialog.process(flow, Request.read(input, output), output);
        String response = output.toString(US_ASCII);
        check(input.available() == 0 && (method.equals("ACK") ? response.equals("\r\n") :
            response.startsWith("\r\nSIP/2.0 200 OK\r\n")), "Unexpected in-memory response");
        return response;
    }

    private static void selfTest() throws Exception {
        // RFC 3711 Appendix B.3 and the published libSRTP AES-CM packet test vector.
        var hex = HexFormat.of();
        byte[] key = hex.parseHex("e1f97a0d3e018be0d64fa32c06de41390ec675ad498afeebb6960b3aabe6");
        check(hex.formatHex(Srtp.derive(key, 0, 16)).equals("c61e7a93744f39ee10734afe3ff7a087") &&
              hex.formatHex(Srtp.derive(key, 1, 20)).equals("cebe321f6ff7716b6fd4ab49af256a156d38baa4") &&
              hex.formatHex(Srtp.derive(key, 2, 14)).equals("30cbbc08863d8c85d49db34a9ae1"), "SRTP KDF vector");
        byte[] plain = hex.parseHex("800f1234decafbadcafebabe" + "ab".repeat(16));
        var client = new Srtp(key);
        check(hex.formatHex(client.protect(plain, 0x1234)).equals(
            "800f1234decafbadcafebabe4e55dc4ce79978d88ca4d215949d2402b78d6acc99ea179b8dbb"),
            "SRTP ciphertext/tag vector");

        var dialog = new Dialog(12000, 12001, false);
        var downlink = new Srtp(dialog.sendMaster);
        String offer = "m=audio 15000 RTP/SAVP 0 101\r\na=crypto:2 " + SUITE + " inline:" +
            Base64.getEncoder().encodeToString(key) + "\r\n";
        for (int i = 0; i <= 4; i++) {
            int flow = i == 0 ? 1 : i; // The first refresh reuses TLS and must not count.
            exchange(dialog, flow, "REGISTER", 1 + i, "");
            String response = exchange(dialog, flow, "INVITE", 10 + i, offer);
            check(response.contains("RTP/SAVP 0\r\n") && response.contains("a=crypto:2 " + SUITE + " inline:") &&
                !response.contains(Base64.getEncoder().encodeToString(key)), "Invalid independent SDES answer");
            check(response.equals(exchange(dialog, flow, "INVITE", 10 + i, offer)), "INVITE retransmission");
            exchange(dialog, flow, "ACK", 10 + i, "");
            long seq = 65534L + i;
            byte[] up = client.protect(tone(42, seq), seq);
            up[20] ^= 1;
            check(dialog.reply(up) == null, "Accepted a corrupt authentication tag");
            up[20] ^= 1;
            long outgoing = dialog.index;
            byte[] down = dialog.reply(up);
            check(down != null && downlink.accept(down) && dialog.reply(up) == null, "SRTP replay or rollover");
            byte[] decoded = downlink.protect(Arrays.copyOf(down, 172), outgoing);
            check(Arrays.equals(Arrays.copyOf(decoded, 172), tone(dialog.source, outgoing)), "Encrypted PCMU tone");
        }
        exchange(dialog, 4, "BYE", 15, "");
        dialog.verify();
        check(dialog.offers == 5 && dialog.recoveries.size() == 3, "Duplicate handover count");
        System.out.println("PASS offline SRTP vectors, rollover, tamper, replay and dialog continuity");
    }

    public static void main(String[] args) {
        try {
            check(args.length == 1, "Expected a temporary fixture keystore or --self-test");
            if (args[0].equals("--self-test")) selfTest();
            else run(Path.of(args[0]));
        } catch (Exception | AssertionError failure) {
            fail(failure);
        }
        if (failed) System.exit(1);
    }
}
