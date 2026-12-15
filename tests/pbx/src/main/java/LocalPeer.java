import javax.sip.*;
import javax.sip.address.*;
import javax.sip.header.*;
import javax.sip.message.*;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.IOException;

/**
 * Loopback-only JAIN SIP test peer. No outside connections, forwarding, calls
 * to the PSTN, credentials or recorded audio. For Android Emulator's 10.0.2.2.
 */
public final class LocalPeer implements SipListener {
    private static final String HOST = "127.0.0.1";
    private static final String GUEST = "10.0.2.2";
    private static final int PORT = 15088;
    private final HeaderFactory headers;
    private final AddressFactory addresses;
    private final MessageFactory messages;
    private final SipProvider provider;
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2);
    private final Map<String, Media> sessions = new ConcurrentHashMap<>();
    private final Map<String, Request> pending = new ConcurrentHashMap<>();
    private final Map<String, Object> invitations = new ConcurrentHashMap<>();
    private final AtomicInteger serial = new AtomicInteger();
    private final AtomicInteger swapDialog = new AtomicInteger();
    private final AtomicInteger retrySubscriptions = new AtomicInteger();
    private volatile long rejectUntil;

    LocalPeer() throws Exception {
        SipFactory f = SipFactory.getInstance();
        f.setPathName("gov.nist");
        Properties p = new Properties();
        p.setProperty("javax.sip.STACK_NAME", "TeleSIPLocal");
        p.setProperty("javax.sip.AUTOMATIC_DIALOG_SUPPORT", "off");
        p.setProperty("gov.nist.javax.sip.TRACE_LEVEL", "0");
        SipStack stack = f.createSipStack(p);
        addresses = f.createAddressFactory();
        headers = f.createHeaderFactory();
        messages = f.createMessageFactory();
        ListeningPoint listener = stack.createListeningPoint(HOST, PORT, "udp");
        provider = stack.createSipProvider(listener);
        provider.addListeningPoint(stack.createListeningPoint(HOST, PORT, "tcp"));
        provider.addSipListener(this);
        stack.start();
        System.out.println("Local SIP fixture ready on loopback UDP/TCP " + PORT);
    }

    private ContactHeader contact() throws Exception {
        return headers.createContactHeader(addresses.createAddress("sip:fixture@" + GUEST + ":" + PORT));
    }

    private static String callId(Message msg) {
        return ((CallIdHeader)msg.getHeader(CallIdHeader.NAME)).getCallId();
    }

    private static String tag(Message msg) {
        return "ts" + Integer.toUnsignedString(callId(msg).hashCode());
    }

    private Response reply(Request req, int code) throws Exception {
        Response response = messages.createResponse(code, req);
        ToHeader to = (ToHeader)response.getHeader(ToHeader.NAME);
        if (to.getTag() == null) to.setTag(tag(req));
        return response;
    }

    private static String sdp(Media media, boolean hold) {
        return "v=0\r\no=fixture 1 " + media.version.incrementAndGet() + " IN IP4 " + GUEST +
            "\r\ns=lab\r\nc=IN IP4 " + GUEST + "\r\nt=0 0\r\nm=audio " + media.socket.getLocalPort() +
            " RTP/AVP 0 101\r\na=rtpmap:0 PCMU/8000\r\na=rtpmap:101 telephone-event/8000\r\n" +
            "a=fmtp:101 0-15\r\na=" + (hold ? "inactive" : "sendrecv") + "\r\n";
    }

    private Request newRequest(SipURI target, String method, CallIdHeader id, String from,
                               String to, String fromTag, String toTag, long sequence) throws Exception {
        ViaHeader via = headers.createViaHeader(HOST, PORT, "udp", "z9hG4bK-local" + serial.incrementAndGet());
        via.setRPort();
        Request request = messages.createRequest(target, method, id, headers.createCSeqHeader(sequence, method),
            headers.createFromHeader(addresses.createAddress(from), fromTag),
            headers.createToHeader(addresses.createAddress(to), toTag), List.of(via),
            headers.createMaxForwardsHeader(10));
        request.addHeader(contact());
        return request;
    }

    private SipURI returnPath(Message msg, String user) throws Exception {
        ViaHeader via = (ViaHeader)msg.getHeader(ViaHeader.NAME);
        int port = via.getRPort();
        if (port <= 0) throw new IllegalArgumentException("Missing rport");
        SipURI uri = addresses.createSipURI(user, HOST);
        uri.setPort(port);
        return uri;
    }

    private void register(Request req) throws Exception {
        String user = ((SipURI)((ToHeader)req.getHeader(ToHeader.NAME)).getAddress().getURI()).getUser();
        if ("denied".equals(user)) { provider.sendResponse(reply(req, 403)); return; }
        if ("retry".equals(user) && rejectUntil == 0) {
            rejectUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            Response unavailable = reply(req, 503);
            unavailable.addHeader(headers.createRetryAfterHeader(6));
            provider.sendResponse(unavailable);
            return;
        }
        if ("retry".equals(user) && System.nanoTime() < rejectUntil - TimeUnit.MILLISECONDS.toNanos(100)) {
            System.out.println("Retry-After violated");
        }
        if ("busy".equals(user)) {
            Response unavailable = reply(req, 503);
            unavailable.addHeader(headers.createRetryAfterHeader(30));
            provider.sendResponse(unavailable);
            return;
        }
        Response ok = reply(req, 200);
        ContactHeader contact = (ContactHeader)req.getHeader(ContactHeader.NAME);
        ExpiresHeader expires = req.getExpires();
        boolean remove = (expires != null && expires.getExpires() == 0) ||
            (contact != null && contact.getExpires() == 0);
        if (contact != null && !contact.isWildCard()) {
            ContactHeader copy = (ContactHeader)contact.clone();
            copy.setExpires(remove ? 0 : 120);
            ok.addHeader(copy);
        }
        ok.setExpires(headers.createExpiresHeader(remove ? 0 : 120));
        provider.sendResponse(ok);
        System.out.println(remove ? "Unregistered" : "Registered");
        if (remove) invitations.remove(user);
        Object ticket = new Object();
        if ("inbound".equals(user) && !remove && invitations.putIfAbsent(user, ticket) == null) {
            SipURI target = returnPath(ok, user);
            timer.schedule(() -> {
                if (invitations.get(user) != ticket) return;
                try {
                    Request invite = newRequest(target, Request.INVITE, provider.getNewCallId(),
                        "sip:4100@" + GUEST + ":" + PORT, "sip:inbound@" + GUEST, "from1", null, 1);
                    Media media = new Media();
                    sessions.put(callId(invite), media);
                    invite.setContent(sdp(media, false), headers.createContentTypeHeader("application","sdp"));
                    provider.getNewClientTransaction(invite).sendRequest();
                    System.out.println("Incoming test started");
                } catch (Exception e) { System.err.println(e.getClass().getSimpleName()); }
            }, 4, TimeUnit.SECONDS);
        }
    }

    private void subscribe(Request req) throws Exception {
        Response ok = reply(req, 200);
        ok.addHeader(contact());
        ok.setExpires(headers.createExpiresHeader(120));
        provider.sendResponse(ok);
        if (req.getExpires() != null && req.getExpires().getExpires() == 0) return;
        FromHeader from = (FromHeader)req.getHeader(FromHeader.NAME);
        ToHeader to = (ToHeader)ok.getHeader(ToHeader.NAME);
        String user = ((SipURI)from.getAddress().getURI()).getUser();
        SipURI target = returnPath(ok, user);
        boolean terminate = "resubscribe".equals(user) && retrySubscriptions.getAndIncrement() == 0;
        if ("resubscribe".equals(user)) System.out.println(terminate ? "Terminating MWI" : "Resubscribed MWI");
        for (int index = 1; index <= 2; index++) {
            boolean waiting = index == 1;
            Request notify = newRequest(target, Request.NOTIFY, (CallIdHeader)req.getHeader(CallIdHeader.NAME),
                to.getAddress().getURI().toString(), from.getAddress().getURI().toString(),
                to.getTag(), from.getTag(), index);
            notify.addHeader(headers.createEventHeader("message-summary"));
            notify.addHeader(headers.createHeader("Subscription-State", terminate
                ? "terminated;reason=timeout;retry-after=3" : "active;expires=120"));
            notify.setContent(waiting && !terminate ? "Messages-Waiting: yes\r\nVoice-Message: 3/2 (1/0)\r\n"
                    : "Messages-Waiting: no\r\n",
                headers.createContentTypeHeader("application","simple-message-summary"));
            timer.schedule(() -> {
                try { provider.getNewClientTransaction(notify).sendRequest(); }
                catch (Exception e) { System.err.println(e.getClass().getSimpleName()); }
            }, waiting ? 300 : 2600, TimeUnit.MILLISECONDS);
            if (terminate) break;
        }
    }

    @Override public void processRequest(RequestEvent event) {
        try {
            Request req = event.getRequest();
            String id = callId(req);
            switch (req.getMethod()) {
                case Request.REGISTER -> register(req);
                case Request.SUBSCRIBE -> subscribe(req);
                case Request.INVITE -> {
                    String destination = ((SipURI)req.getRequestURI()).getUser();
                    if ("9001".equals(destination)) {
                        provider.sendResponse(reply(req, 486));
                        System.out.println("Sent busy");
                        return;
                    }
                    boolean reinvite = sessions.containsKey(id);
                    if (!reinvite) {
                        Response ringing = reply(req, 180);
                        ringing.addHeader(contact());
                        provider.sendResponse(ringing);
                        if ("9000".equals(destination)) {
                            pending.put(id, req);
                            return;
                        }
                        sessions.put(id, new Media());
                    }
                    Media media = sessions.get(id);
                    if (!reinvite) {
                        if ("9003".equals(destination)) media.swapIndex = swapDialog.incrementAndGet();
                        media.repeatAnswer = "9006".equals(destination);
                        media.rejection = switch (destination) {
                            case "9004" -> 488;
                            case "9005" -> 200;
                            default -> 0;
                        };
                    }
                    String offer = new String(req.getRawContent(), java.nio.charset.StandardCharsets.US_ASCII);
                    boolean held = offer.contains("a=sendonly") || offer.contains("a=inactive");
                    System.out.println("INVITE hold=" + held + " calls=" + sessions.size());
                    if (reinvite && held && media.rejection == 488) {
                        provider.sendResponse(reply(req, 488));
                        return;
                    }
                    Response ok = reply(req, 200);
                    ok.addHeader(contact());
                    boolean badAnswer = reinvite && held && media.rejection == 200;
                    ok.setContent(badAnswer ? "invalid\r\n" : sdp(media, held), headers.createContentTypeHeader("application","sdp"));
                    if (badAnswer) media.invalidAnswer = true;
                    if ("9002".equals(destination) && !reinvite) {
                        Response progress = reply(req, 183);
                        progress.addHeader(contact());
                        progress.setContent(sdp(media, false), headers.createContentTypeHeader("application","sdp"));
                        provider.sendResponse(progress);
                        timer.schedule(() -> {
                            try {
                                if (sessions.get(id) == media) {
                                    media.finalResponse = System.nanoTime();
                                    provider.sendResponse(ok);
                                }
                            } catch (SipException e) { System.err.println("Early media response error"); }
                        }, 2800, TimeUnit.MILLISECONDS);
                    } else {
                        media.finalResponse = System.nanoTime();
                        provider.sendResponse(ok);
                        if (media.repeatAnswer && !reinvite) {
                            timer.schedule(() -> {
                                try {
                                    if (sessions.get(id) == media) provider.sendResponse(ok);
                                } catch (SipException e) { System.err.println("Duplicate response error"); }
                            }, 850, TimeUnit.MILLISECONDS);
                        }
                    }
                }
                case Request.ACK -> {
                    Media current = sessions.get(id);
                    if (current != null && current.repeatAnswer && current.acks.incrementAndGet() == 2)
                        System.out.println("Duplicate 2xx acknowledged");
                    System.out.println(current != null && current.invalidAnswer ? "ACK after invalid answer" : "ACK");
                }
                case Request.CANCEL, Request.BYE -> {
                    Media media = sessions.remove(id);
                    if (media != null) media.socket.close();
                    provider.sendResponse(reply(req, 200));
                    Request early = pending.remove(id);
                    if (early != null) provider.sendResponse(reply(early, 487));
                    System.out.println(req.getMethod() + " acknowledged at " + System.currentTimeMillis() + ", remaining=" + sessions.size());
                }
                case Request.INFO, Request.OPTIONS -> {
                    System.out.println(req.getMethod());
                    if (Request.INFO.equals(req.getMethod()) && req.getRawContent() != null) {
                        String body = new String(req.getRawContent(), java.nio.charset.StandardCharsets.US_ASCII);
                        var duration = java.util.regex.Pattern.compile("(?i)Duration\\s*=\\s*(\\d+)").matcher(body);
                        if (duration.find()) System.out.println("INFO length " + duration.group(1));
                    }
                    provider.sendResponse(reply(req, 200));
                }
                default -> provider.sendResponse(reply(req, 405));
            }
        } catch (Exception e) { System.err.println(e.getClass().getSimpleName() + " handling request"); }
    }

    @Override public void processResponse(ResponseEvent event) {
        try {
            Response resp = event.getResponse();
            CSeqHeader cseq = (CSeqHeader)resp.getHeader(CSeqHeader.NAME);
            System.out.println(cseq.getMethod() + " " + resp.getStatusCode());
            if (Request.INVITE.equals(cseq.getMethod()) && resp.getStatusCode() >= 300) {
                Media media = sessions.remove(callId(resp));
                if (media != null) media.socket.close();
            }
            if (!Request.INVITE.equals(cseq.getMethod()) || resp.getStatusCode() != 200) return;
            Request original = event.getClientTransaction().getRequest();
            Request ack = newRequest((SipURI)original.getRequestURI(), Request.ACK,
                (CallIdHeader)resp.getHeader(CallIdHeader.NAME), "sip:4100@" + GUEST + ":" + PORT,
                "sip:inbound@" + GUEST, "from1", ((ToHeader)resp.getHeader(ToHeader.NAME)).getTag(), 1);
            provider.sendRequest(ack);
        } catch (Exception e) { System.err.println(e.getClass().getSimpleName() + " handling response"); }
    }
    @Override public void processTimeout(TimeoutEvent e) {}
    @Override public void processIOException(IOExceptionEvent e) {}
    @Override public void processTransactionTerminated(TransactionTerminatedEvent e) {}
    @Override public void processDialogTerminated(DialogTerminatedEvent e) {}

    private static class Media {
        private final DatagramSocket socket;
        private final AtomicInteger version = new AtomicInteger();
        private volatile long finalResponse;
        private volatile int swapIndex;
        private volatile int rejection;
        private volatile boolean invalidAnswer;
        private volatile boolean repeatAnswer;
        private final AtomicInteger acks = new AtomicInteger();
        Media() throws IOException {
            socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(HOST), 0));
            socket.setSoTimeout(90000);
            Thread.startVirtualThread(() -> {
                // Symmetric RTP: send 1 kHz PCMU to the observed loopback sender only.
                ByteBuffer frame = ByteBuffer.allocate(172);
                frame.putShort((short)0x8000).putShort((short)0).putInt(0).putInt(0x2a931580);
                int[] wave = {255, 137, 128, 137, 255, 9, 0, 9};
                for (int i=0; i<160; i++) frame.put((byte)wave[i%8]);
                int seq = 0;
                int previous = -1;
                int received = 0;
                boolean matches = true;
                try (socket) {
                    while (!socket.isClosed()) {
                        DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
                        socket.receive(packet);
                        if (!packet.getAddress().isLoopbackAddress() || packet.getLength()<12) continue;
                        if ((packet.getData()[1] & 127) == 101) {
                            int stamp = ByteBuffer.wrap(packet.getData()).getInt(4);
                            if (stamp != previous && packet.getLength() >= 16) {
                                long delay = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - finalResponse);
                                int[] expected = {2, 3, 4, 11};
                                if (swapIndex != 0) {
                                    boolean correct = received == 0 && (packet.getData()[12] & 255) == (swapIndex == 1 ? 2 : 8);
                                    System.out.println("Dialog " + swapIndex + " isolated=" + correct);
                                }
                                matches &= finalResponse != 0 && received < expected.length &&
                                    (packet.getData()[12] & 255) == expected[received];
                                ++received;
                                System.out.println("RTP event " + received + " at " + delay + "ms after answer");
                                if (received == 4 && matches) System.out.println("Expected sequence verified");
                            }
                            previous = stamp;
                            continue;
                        }
                        frame.putShort(2,(short)++seq).putInt(4,seq*160);
                        socket.send(new DatagramPacket(frame.array(), frame.capacity(), packet.getSocketAddress()));
                    }
                } catch (IOException ignored) { }
            });
        }
    }

    public static void main(String[] args) throws Exception { new LocalPeer(); }
}
