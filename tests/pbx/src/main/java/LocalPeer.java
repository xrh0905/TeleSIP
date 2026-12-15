import javax.sip.*;
import javax.sip.address.*;
import javax.sip.header.*;
import javax.sip.message.*;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
    private final Map<String, Renewal> renewals = new ConcurrentHashMap<>();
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
        String formats = "0 101\r\na=rtpmap:0 PCMU/8000\r\na=rtpmap:101 telephone-event/8000\r\n" +
            "a=fmtp:101 0-15\r\n";
        if (media.reports != null)
            formats = "0\r\na=rtpmap:0 PCMU/8000\r\na=rtcp:" + media.reports.socket.getLocalPort() + "\r\n";
        if (media.path != null) formats = "0\r\na=rtpmap:0 PCMU/8000\r\na=ptime:20\r\n";
        if (media.events != null) formats = media.events.formats();
        return "v=0\r\no=fixture 1 " + media.version.incrementAndGet() + " IN IP4 " + GUEST +
            "\r\ns=lab\r\nc=IN IP4 " + GUEST + "\r\nt=0 0\r\nm=audio " + media.socket.getLocalPort() +
            " RTP/AVP " + formats + "a=" + (hold ? "inactive" : "sendrecv") + "\r\n";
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

    // Only dialog metadata survives a request. The test uses a fixed fake account.
    private record Renewal(String subscriberTag, long sequence, long challenge, int notifications) {}

    private void trackRenewal(String id, Renewal state, int lifetime) {
        renewals.put(id, state);
        timer.schedule(() -> renewals.remove(id, state), lifetime + 30, TimeUnit.SECONDS);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static boolean authorizedRefresh(Request req, String nonce) throws Exception {
        AuthorizationHeader auth = (AuthorizationHeader)req.getHeader(AuthorizationHeader.NAME);
        if (auth == null || !"Digest".equalsIgnoreCase(auth.getScheme()) ||
            !"SHA-256".equalsIgnoreCase(auth.getAlgorithm()) || !"auth".equals(auth.getQop()) ||
            !"mwirenew".equals(auth.getUsername()) || !"fixture.invalid".equals(auth.getRealm()) ||
            !nonce.equals(auth.getNonce()) || auth.getCNonce() == null || auth.getCNonce().isEmpty() ||
            auth.getNonceCount() <= 0 || auth.getURI() == null ||
            !req.getRequestURI().toString().equals(auth.getURI().toString())) return false;
        String response = sha256(sha256("mwirenew:fixture.invalid:fixture") + ":" + nonce + ":" +
            HexFormat.of().toHexDigits(auth.getNonceCount()) + ":" + auth.getCNonce() + ":auth:" +
            sha256("SUBSCRIBE:" + auth.getURI()));
        return response.equalsIgnoreCase(auth.getResponse());
    }

    private synchronized void renewSubscription(Request req, FromHeader from) throws Exception {
        String id = callId(req);
        Response ok = reply(req, 200);
        ok.addHeader(contact());
        if (req.getExpires() != null && req.getExpires().getExpires() == 0) {
            renewals.remove(id);
            ok.setExpires(headers.createExpiresHeader(0));
            provider.sendResponse(ok);
            return;
        }
        Renewal prior = renewals.get(id);
        long seq = ((CSeqHeader)req.getHeader(CSeqHeader.NAME)).getSeqNumber();
        String targetTag = ((ToHeader)req.getHeader(ToHeader.NAME)).getTag();
        boolean initial = targetTag == null;
        if (from.getTag() == null || (!initial && (prior == null || !targetTag.equals(tag(req)))) ||
            (prior != null && (!prior.subscriberTag.equals(from.getTag()) || seq < prior.sequence ||
                (!initial && seq == prior.sequence && prior.challenge == 0) ||
                (initial && (seq != prior.sequence || prior.challenge != 0))))) {
            provider.sendResponse(reply(req, 481));
            return;
        }
        boolean repeated = prior != null && prior.sequence == seq;
        long challenge = initial ? 0 : prior.challenge == 0 ? seq : prior.challenge;
        String nonce = sha256("fixture:" + id + ":" + challenge);
        if (!initial && seq == challenge) {
            Response denied = reply(req, 401);
            denied.addHeader(headers.createHeader(WWWAuthenticateHeader.NAME,
                "Digest realm=\"fixture.invalid\", nonce=\"" + nonce + "\", algorithm=SHA-256, qop=\"auth\""));
            if (!repeated) {
                trackRenewal(id, new Renewal(from.getTag(), seq, challenge, prior.notifications), 15);
                System.out.println("MWI refresh challenged");
            }
            provider.sendResponse(denied);
            return;
        }
        if (!initial && !authorizedRefresh(req, nonce)) {
            provider.sendResponse(reply(req, 403));
            return;
        }
        int lifetime = initial ? 15 : 120;
        ok.setExpires(headers.createExpiresHeader(lifetime));
        provider.sendResponse(ok);
        if (repeated) return;
        Renewal next = new Renewal(from.getTag(), seq, challenge, initial ? 1 : prior.notifications + 1);
        trackRenewal(id, next, lifetime);
        ToHeader to = (ToHeader)ok.getHeader(ToHeader.NAME);
        Request notify = newRequest(returnPath(ok, "mwirenew"), Request.NOTIFY,
            (CallIdHeader)req.getHeader(CallIdHeader.NAME), to.getAddress().getURI().toString(),
            from.getAddress().getURI().toString(), to.getTag(), from.getTag(), next.notifications);
        notify.addHeader(headers.createEventHeader("message-summary"));
        notify.addHeader(headers.createHeader("Subscription-State", "active;expires=" + lifetime));
        notify.setContent("Messages-Waiting: yes\r\nVoice-Message: " + (initial ? 3 : 5) + "/0\r\n",
            headers.createContentTypeHeader("application","simple-message-summary"));
        timer.schedule(() -> {
            if (renewals.get(id) != next) return;
            try { provider.getNewClientTransaction(notify).sendRequest(); }
            catch (Exception e) { System.err.println("MWI NOTIFY failed"); }
        }, 300, TimeUnit.MILLISECONDS);
    }

    private void subscribe(Request req) throws Exception {
        FromHeader from = (FromHeader)req.getHeader(FromHeader.NAME);
        String user = ((SipURI)from.getAddress().getURI()).getUser();
        if ("mwirenew".equals(user)) {
            renewSubscription(req, from);
            return;
        }
        Response ok = reply(req, 200);
        ok.addHeader(contact());
        ok.setExpires(headers.createExpiresHeader(120));
        provider.sendResponse(ok);
        if (req.getExpires() != null && req.getExpires().getExpires() == 0) return;
        ToHeader to = (ToHeader)ok.getHeader(ToHeader.NAME);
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
                    Media current = sessions.get(id);
                    boolean reinvite = current != null;
                    PathTest path = reinvite ? current.path : switch (destination) {
                        case "9010", "9011", "9012", "9013" -> new PathTest(destination);
                        default -> null;
                    };
                    if (path != null) {
                        // Leave received/rport as filled by the UDP channel. RequestEventExt can
                        // expose the advertised Via port instead of the host NAT mapping.
                        if (!(event instanceof gov.nist.javax.sip.RequestEventExt remote) ||
                            remote.getRemotePort() <= 0 ||
                            !InetAddress.getByName(remote.getRemoteIpAddress()).isLoopbackAddress()) return;
                    }
                    if (!reinvite) {
                        Response ringing = reply(req, 180);
                        ringing.addHeader(contact());
                        provider.sendResponse(ringing);
                        if ("9000".equals(destination)) {
                            pending.put(id, req);
                            return;
                        }
                        EventCheck events = null;
                        if ("9008".equals(destination) || "9009".equals(destination)) {
                            int rate = "9008".equals(destination) ? 8000 : 48000;
                            events = EventCheck.negotiate(new String(req.getRawContent(), StandardCharsets.US_ASCII), rate);
                            if (events == null) {
                                System.out.println("FAIL RFC4733 missing Opus or telephone-event/" + rate);
                                provider.sendResponse(reply(req, 488));
                                return;
                            }
                        }
                        sessions.put(id, new Media("9007".equals(destination), events, path));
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
                    LateInvite late = path != null && reinvite &&
                        ((ToHeader)req.getHeader(ToHeader.NAME)).getTag() != null ? path.late : null;
                    if (late != null && late.defer(ok)) return;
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
                        if (late != null) {
                            timer.schedule(() -> {
                                if (sessions.get(id) != media) return;
                                try { late.replay(ok, provider); }
                                catch (Exception e) { System.err.println("NET 9013 late response failed"); }
                            }, 250, TimeUnit.MILLISECONDS);
                        }
                        if (path != null) {
                            ViaHeader via = (ViaHeader)req.getHeader(ViaHeader.NAME);
                            path.accepted(((CSeqHeader)req.getHeader(CSeqHeader.NAME)).getSeqNumber(),
                                offer, held, via.getReceived(), via.getRPort());
                        }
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
                    if (current != null && current.path != null && current.path.late != null)
                        current.path.late.ack(req);
                    if (current != null && current.repeatAnswer && current.acks.incrementAndGet() == 2)
                        System.out.println("Duplicate 2xx acknowledged");
                    System.out.println(current != null && current.invalidAnswer ? "ACK after invalid answer" : "ACK");
                }
                case Request.CANCEL, Request.BYE -> {
                    Media current = sessions.get(id);
                    if (Request.CANCEL.equals(req.getMethod()) && current != null &&
                        current.path != null && current.path.late != null && current.path.late.delayed(req)) {
                        // Cancelling a re-INVITE does not end the established dialog.
                        provider.sendResponse(reply(req, 200));
                        return;
                    }
                    Media media = sessions.remove(id);
                    if (media != null) media.close();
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
            if (Request.NOTIFY.equals(cseq.getMethod()) && resp.getStatusCode() == 200) {
                Renewal active = renewals.get(callId(resp));
                if (active != null && cseq.getSeqNumber() == active.notifications &&
                    tag(resp).equals(((FromHeader)resp.getHeader(FromHeader.NAME)).getTag()) &&
                    active.subscriberTag.equals(((ToHeader)resp.getHeader(ToHeader.NAME)).getTag())) {
                    if (active.notifications == 1) System.out.println("MWI initial count=3");
                    if (active.notifications == 2) System.out.println("PASS MWI in-dialog Digest count=5");
                }
            }
            if (Request.INVITE.equals(cseq.getMethod()) && resp.getStatusCode() >= 300) {
                Media media = sessions.remove(callId(resp));
                if (media != null) media.close();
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

    // Hold the first refresh success across a second network change. A duplicate
    // ACK for the current transaction must never count as an ACK for the old one.
    private static final class LateInvite {
        private Response previous;
        private long latest = -1;
        private boolean replayed, oldAck, newAck;

        private static long sequence(Message message) {
            return ((CSeqHeader)message.getHeader(CSeqHeader.NAME)).getSeqNumber();
        }

        private boolean sameDialog(Message message) {
            return previous != null && callId(previous).equals(callId(message)) &&
                Objects.equals(((FromHeader)previous.getHeader(FromHeader.NAME)).getTag(),
                    ((FromHeader)message.getHeader(FromHeader.NAME)).getTag()) &&
                Objects.equals(((ToHeader)previous.getHeader(ToHeader.NAME)).getTag(),
                    ((ToHeader)message.getHeader(ToHeader.NAME)).getTag());
        }

        synchronized boolean delayed(Request request) {
            return sameDialog(request) && sequence(request) == sequence(previous);
        }

        synchronized boolean defer(Response response) {
            if (previous == null) {
                previous = (Response)response.clone();
                System.out.println("NET 9013 first reINVITE deferred");
            }
            if (!sameDialog(response) || sequence(response) <= sequence(previous)) return true;
            if (latest < 0) latest = sequence(response);
            return false;
        }

        synchronized void replay(Response current, SipProvider provider) throws Exception {
            if (replayed || sequence(current) != latest) return;
            // Use the fresh UDP mapping without modifying either received request.
            ViaHeader route = (ViaHeader)current.getHeader(ViaHeader.NAME).clone();
            ViaHeader original = (ViaHeader)previous.getHeader(ViaHeader.NAME);
            route.setBranch(original.getBranch());
            if (route.getReceived() != null) route.setHost(original.getHost());
            if (route.getRPort() > 0 && original.getPort() > 0) route.setPort(original.getPort());
            previous.setHeader(route);
            provider.sendResponse(previous);
            replayed = true;
            System.out.println("NET 9013 late 200 sent");
        }

        synchronized void ack(Request request) {
            if (!sameDialog(request) || (oldAck && newAck)) return;
            if (replayed && sequence(request) == sequence(previous)) oldAck = true;
            if (sequence(request) == latest) newAck = true;
            if (oldAck && newAck) System.out.println("PASS late reINVITE ACK");
        }
    }

    // Per-dialog network probes. Never send media to an address taken from the SDP.
    private static final class PathTest {
        private final String mode, prefix;
        private final LateInvite late;
        private long cseq = -1;
        private int sdpHash, sdpIp, sdpPort, sipIp, sipPort;
        private InetSocketAddress source;
        private boolean held = true, blocked, interrupted, resume;
        private int sent;

        PathTest(String mode) {
            this.mode = mode;
            late = mode.equals("9013") ? new LateInvite() : null;
            prefix = "NET " + mode + " ";
        }

        synchronized void accepted(long sequence, String offer, boolean hold, String ip, int port) {
            if (sequence <= cseq) return; // A retransmission cannot clear the outage.
            int address = 0, audioPort = 0;
            boolean audio = false, session = true;
            for (String line : offer.split("\\R")) {
                if (line.startsWith("m=")) {
                    if (audio) break;
                    session = false;
                    audio = line.startsWith("m=audio ");
                    if (audio) audioPort = line.split("\\s+")[1].hashCode();
                }
                if ((audio || session) && line.startsWith("c=")) address = line.hashCode();
            }
            if (cseq >= 0) {
                System.out.println(prefix + "reINVITE hold=" + hold + " sdpChanged=" + (sdpHash != offer.hashCode())
                    + " sdpIpChanged=" + (address != sdpIp) + " sdpPortChanged=" + (audioPort != sdpPort)
                    + " sipIpChanged=" + (Objects.hashCode(ip) != sipIp) + " sipPortChanged=" + (port != sipPort));
                resume = !hold;
                if (!hold && mode.equals("9011")) blocked = false;
            }
            held = hold;
            cseq = sequence;
            sdpHash = offer.hashCode();
            sdpIp = address;
            sdpPort = audioPort;
            sipIp = Objects.hashCode(ip);
            sipPort = port;
        }

        synchronized void send(DatagramSocket socket, DatagramPacket frame) throws IOException {
            InetSocketAddress peer = (InetSocketAddress)frame.getSocketAddress();
            if (!peer.getAddress().isLoopbackAddress()) return;
            if (source != null && !source.equals(peer))
                System.out.println(prefix + "RTP ipChanged=" + !source.getAddress().equals(peer.getAddress())
                    + " portChanged=" + (source.getPort() != peer.getPort()));
            source = peer;
            if (held || blocked) return;
            // 150 successful 20 ms PCMU frames. A hold pauses this counter.
            if ((mode.equals("9011") || mode.equals("9012")) && !interrupted && sent == 150) {
                interrupted = blocked = true;
                System.out.println(prefix + "RTP dropped");
                return;
            }
            socket.send(frame);
            if (sent++ == 0) System.out.println(prefix + "RTP started");
            else if (resume) System.out.println(prefix + "RTP resumed");
            resume = false;
        }
    }

    // One report block for the sender of this SR, followed by SDES/CNAME.
    // The emulated 12.5% upstream loss is independent of the 5% downlink loss.
    private static final class Reports {
        private final DatagramSocket socket;
        private volatile int source, highest = -1;

        Reports(DatagramSocket socket) { this.socket = socket; }

        void observe(ByteBuffer rtp) {
            int ssrc = rtp.getInt(8), seq = Short.toUnsignedInt(rtp.getShort(2));
            if (source != ssrc || highest == -1) {
                source = ssrc;
                highest = seq;
            } else {
                int delta = (short)(seq - highest);
                if (delta > 0) highest += delta;
            }
        }

        static byte[] reply(ByteBuffer sr, int highest, int dlsr) {
            int lsr = sr.getInt(10); // Middle 32 bits of the 64-bit NTP timestamp.
            int lost = Math.min(0x7fffff, sr.getInt(20) >>> 3);
            return ByteBuffer.allocate(48)
                .putInt(0x81c90007).putInt(Media.SSRC).putInt(sr.getInt(4))
                .putInt((32 << 24) | lost).putInt(highest).putInt(40).putInt(lsr).putInt(dlsr)
                .putInt(0x81ca0003).putInt(Media.SSRC).put((byte)1).put((byte)4)
                .put("loop".getBytes(StandardCharsets.US_ASCII)).putShort((short)0).array();
        }

        void listen() {
            boolean reported = false;
            try (socket) {
                while (!socket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
                    socket.receive(packet);
                    long received = System.nanoTime();
                    if (!packet.getAddress().isLoopbackAddress() || packet.getLength() < 28) continue;
                    ByteBuffer sr = ByteBuffer.wrap(packet.getData());
                    int size = (Short.toUnsignedInt(sr.getShort(2)) + 1) * 4;
                    if ((sr.get(0) & 0xc0) != 0x80 || (sr.get(1) & 255) != 200 ||
                        size < 28 || size > packet.getLength() || highest <= 0 || sr.getInt(4) != source) continue;
                    // Account for processing in DLSR, then add a separate 30 ms network delay.
                    Thread.sleep(10);
                    int dlsr = (int)((System.nanoTime() - received) * 65536 / 1_000_000_000L);
                    byte[] rr = reply(sr, highest, dlsr);
                    Thread.sleep(30);
                    socket.send(new DatagramPacket(rr, rr.length, packet.getSocketAddress()));
                    if (!reported) System.out.println("PASS RTCP RR PCMU/8000");
                    reported = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) { }
        }
    }

    // Verify the two presses from packet timing and flags only. No key values,
    // microphone payloads, addresses or session identifiers are retained.
    private static final class EventCheck {
        private final int opus, event, rate;
        private int audioStamp, startAudio, startStamp, ticks, ends, completed;
        private boolean audioSeen, failed;

        private EventCheck(int opus, int event, int rate) {
            this.opus = opus;
            this.event = event;
            this.rate = rate;
        }

        static EventCheck negotiate(String offer, int rate) {
            List<String> offered = null;
            int opus = -1, event = -1;
            for (String line : offer.split("\\R")) {
                if (line.startsWith("m=")) {
                    if (offered != null) break;
                    if (!line.startsWith("m=audio ")) continue;
                    String[] m = line.split("\\s+");
                    if (m.length < 5 || m[1].equals("0")) continue;
                    offered = Arrays.asList(m).subList(3, m.length);
                } else if (offered != null && line.startsWith("a=rtpmap:")) {
                    String[] map = line.substring(9).split("\\s+");
                    if (map.length != 2 || !map[0].matches("[0-9]{1,3}") || !offered.contains(map[0])) continue;
                    int pt = Integer.parseInt(map[0]);
                    if (pt > 127) continue;
                    if (map[1].equalsIgnoreCase("opus/48000/2")) opus = pt;
                    if (map[1].equalsIgnoreCase("telephone-event/" + rate)) event = pt;
                }
            }
            return opus < 0 || event < 0 || opus == event ? null : new EventCheck(opus, event, rate);
        }

        String formats() {
            return opus + " " + event + "\r\na=rtpmap:" + opus + " opus/48000/2\r\na=rtpmap:" + event +
                " telephone-event/" + rate + "\r\na=fmtp:" + event + " 0-15\r\na=ptime:20\r\n";
        }

        void accept(ByteBuffer rtp) {
            if (failed) return;
            if ((rtp.get(1) & 127) == opus) {
                audioStamp = rtp.getInt(4);
                audioSeen = true;
                return;
            }
            failed = !check(rtp);
            if (failed || completed == 2)
                System.out.println((failed ? "FAIL" : "PASS") + " RFC4733 Opus/48000 telephone-event/" + rate);
        }

        private boolean check(ByteBuffer rtp) {
            int header = rtp.get(0) & 255;
            int pos = 12 + 4 * (header & 15);
            if ((header & 0x10) != 0) {
                if (pos + 4 > rtp.limit()) return false;
                pos += 4 + Short.toUnsignedInt(rtp.getShort(pos + 2)) * 4;
            }
            if ((header & 0xc0) != 0x80 || pos + 4 > rtp.limit() || (rtp.get(1) & 127) != event) return false;
            boolean marker = (rtp.get(1) & 128) != 0;
            boolean end = (rtp.get(pos + 1) & 128) != 0;
            int stamp = rtp.getInt(4), duration = Short.toUnsignedInt(rtp.getShort(pos + 2));
            if (marker != (ticks == 0) || completed >= 2 || !audioSeen) return false;
            if (marker) {
                if (completed == 1) {
                    // Compare the elapsed time between the two starts on both RTP clocks.
                    long audioDelta = Integer.toUnsignedLong(audioStamp - startAudio);
                    long eventDelta = Integer.toUnsignedLong(stamp - startStamp) * (48000 / rate);
                    if (audioDelta < 480 * 48 || Math.abs(eventDelta - audioDelta) > 40 * 48) return false;
                }
                startStamp = stamp;
                startAudio = audioStamp;
            }
            int step = rate / 50; // ptime=20
            if (!end) {
                if (ends != 0) return false;
                ticks += step;
            }
            // Three reports at 65535 with E=0, then a continuation using M=0
            // and the advanced timestamp. All elapsed ticks must carry over.
            int offset = ticks > 65535 + 3 * step ? 65535 : 0;
            if (stamp != startStamp + offset || duration != Math.min(65535, ticks - offset)) return false;
            if (!end) return true;
            int millis = ticks / (rate / 1000);
            if (completed == 0 ? millis < 80 || millis > 200 : millis < 1850 || millis > 2250) return false;
            if (++ends == 3) {
                completed++;
                ticks = ends = 0;
            }
            return true;
        }
    }

    private static class Media {
        private static final int SSRC = 0x2a931580;
        private final DatagramSocket socket;
        private final Reports reports;
        private final EventCheck events;
        private final PathTest path;
        private final AtomicInteger version = new AtomicInteger();
        private volatile long finalResponse;
        private volatile int swapIndex;
        private volatile int rejection;
        private volatile boolean invalidAnswer;
        private volatile boolean repeatAnswer;
        private final AtomicInteger acks = new AtomicInteger();
        Media() throws IOException { this(false, null, null); }

        Media(boolean quality, EventCheck events, PathTest path) throws IOException {
            this.events = events;
            this.path = path;
            InetAddress local = InetAddress.getByName(HOST);
            DatagramSocket control = null, rtp = null;
            for (int i = 0; i < 64; i++) {
                rtp = new DatagramSocket(new InetSocketAddress(local, 0));
                if (!quality) break;
                int port = rtp.getLocalPort();
                if ((port & 1) == 0) {
                    try {
                        control = new DatagramSocket(new InetSocketAddress(local, port + 1));
                        break;
                    } catch (SocketException busy) { /* Try another adjacent pair. */ }
                }
                rtp.close();
            }
            if (quality && control == null) throw new SocketException("No loopback RTP/RTCP pair");
            socket = rtp;
            socket.setSoTimeout(path == null ? 90000 : 300000);
            reports = control == null ? null : new Reports(control);
            if (reports != null) Thread.startVirtualThread(reports::listen);
            Thread.startVirtualThread(() -> {
                // Symmetric RTP: send 1 kHz PCMU to the observed loopback sender only.
                ByteBuffer frame = ByteBuffer.allocate(172);
                frame.putShort((short)0x8000).putShort((short)0).putInt(0).putInt(SSRC);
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
                        if (path != null && ((packet.getData()[0] & 0xc0) != 0x80 ||
                            (packet.getData()[1] & 127) != 0 || packet.getLength() == 12)) continue;
                        if (events != null) {
                            ByteBuffer rtpFrame = ByteBuffer.wrap(packet.getData(), 0, packet.getLength());
                            events.accept(rtpFrame);
                            // Mirror only negotiated Opus frames, with an independent SSRC and
                            // sequence counter. Never echo keypad events or retain media.
                            if ((rtpFrame.get(0) & 0xc0) == 0x80 && (rtpFrame.get(1) & 127) == events.opus &&
                                packet.getLength() > 12) {
                                rtpFrame.putShort(2, (short)++seq).putInt(8, ~rtpFrame.getInt(8));
                                socket.send(packet);
                            }
                            continue;
                        }
                        if (reports != null) {
                            if ((packet.getData()[1] & 127) != 0) continue;
                            reports.observe(ByteBuffer.wrap(packet.getData()));
                        }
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
                        if (reports != null && seq % 20 == 0) continue;
                        DatagramPacket response = new DatagramPacket(frame.array(), frame.capacity(), packet.getSocketAddress());
                        if (path != null) path.send(socket, response);
                        else socket.send(response);
                    }
                } catch (IOException ignored) { }
                finally { close(); }
            });
        }

        void close() {
            socket.close();
            if (reports != null) reports.socket.close();
        }
    }

    public static void main(String[] args) throws Exception { new LocalPeer(); }
}
