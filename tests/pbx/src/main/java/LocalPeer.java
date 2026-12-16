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
    private final Map<String, IncomingPlan> invitations = new ConcurrentHashMap<>();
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
        return sdp(media, hold, media.codec);
    }

    private static String sdp(Media media, boolean hold, CodecOffer codec) {
        String formats = "0 101\r\na=rtpmap:0 PCMU/8000\r\na=rtpmap:101 telephone-event/8000\r\n" +
            "a=fmtp:101 0-15\r\n";
        if (media.reports != null)
            formats = "0\r\na=rtpmap:0 PCMU/8000\r\na=rtcp:" + media.reports.socket.getLocalPort() + "\r\n";
        if (media.path != null) formats = "0\r\na=rtpmap:0 PCMU/8000\r\na=ptime:20\r\n";
        if (media.events != null) formats = media.events.formats();
        if (codec != null) formats = codec.formats();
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
        if (user != null && Set.of("inbound", "named", "anonymous", "quiet").contains(user))
            updateIncoming(user, ok, remove);
    }

    private static final class IncomingPlan {
        final String user;
        volatile SipURI target;
        volatile boolean secondPending;
        IncomingPlan(String user) { this.user = user; }
    }

    private record Incoming(IncomingPlan plan, SipURI target, boolean second) {
        String caller() {
            String suffix = "@" + GUEST + ":" + PORT;
            return switch (plan.user) {
                case "named" -> "\"值班 \\\"Alice\\\"\" <sip:4101" + suffix + ">";
                case "anonymous" -> "\"隐私 Bob\" <sip:4102" + suffix + ">";
                case "quiet" -> (second ? "sip:4104" : "sip:4103") + suffix;
                default -> "sip:4100" + suffix;
            };
        }

        String recipient() { return "sip:" + plan.user + "@" + GUEST; }
        String fromTag() { return second ? "from2" : "from1"; }
    }

    private synchronized void updateIncoming(String user, Response ok, boolean remove) throws Exception {
        IncomingPlan plan = invitations.get(user);
        if (remove) {
            if (plan != null) {
                plan.target = null;
                if (!plan.secondPending) invitations.remove(user, plan);
            }
            return;
        }
        // A refresh can move the UDP mapping. Keep the original deadline and
        // use the latest observed loopback route when the scheduled call starts.
        SipURI target = returnPath(ok, user);
        IncomingPlan active = plan != null ? plan : new IncomingPlan(user);
        active.target = target;
        if (plan == null) {
            invitations.put(user, active);
            timer.schedule(() -> sendIncoming(active, false, 0), user.equals("quiet") ? 2500 : 4000,
                TimeUnit.MILLISECONDS);
        }
        timer.schedule(() -> {
            if (active.target == target) invitations.remove(user, active);
        }, 120, TimeUnit.SECONDS);
    }

    private void sendIncoming(IncomingPlan plan, boolean second, int retry) {
        if (invitations.get(plan.user) != plan) return;
        SipURI target = plan.target;
        if (target == null) {
            // DND can be switched off during a brief re-registration.
            if (retry < 12) timer.schedule(() -> sendIncoming(plan, second, retry + 1), 500, TimeUnit.MILLISECONDS);
            else invitations.remove(plan.user, plan);
            return;
        }
        if (second) plan.secondPending = false;
        Incoming leg = new Incoming(plan, target, second);
        Media media = null;
        String id = null;
        try {
            Request invite = newRequest(target, Request.INVITE, provider.getNewCallId(),
                leg.caller(), leg.recipient(), leg.fromTag(), null, 1);
            if (plan.user.equals("anonymous")) invite.addHeader(headers.createHeader("Privacy", "id"));
            id = callId(invite);
            media = new Media();
            media.incoming = leg;
            sessions.put(id, media);
            invite.setContent(sdp(media, false), headers.createContentTypeHeader("application","sdp"));
            provider.getNewClientTransaction(invite).sendRequest();
            System.out.println("Incoming test started");
        } catch (Exception e) {
            if (media != null && sessions.remove(id, media)) media.close();
            System.err.println("Incoming test could not start");
        }
    }

    private void incomingResponse(Response response) throws Exception {
        String id = callId(response);
        Media media = sessions.get(id);
        if (media == null || media.incoming == null) return;
        Incoming leg = media.incoming;
        IncomingPlan plan = leg.plan;
        boolean quietFirst = plan.user.equals("quiet") && !leg.second;
        if (response.getStatusCode() >= 300) {
            // Retransmitted final responses must not schedule extra calls.
            if (!sessions.remove(id, media)) return;
            media.close();
            if (response.getStatusCode() == 302) {
                ContactHeader contact = (ContactHeader)response.getHeader(ContactHeader.NAME);
                String redirected = contact == null ? "" : contact.getAddress().getURI().toString();
                String expected = "sip:7001@10.0.2.2:15088;transport=udp";
                System.out.println((expected.equals(redirected) ? "PASS" : "FAIL") + " deflect " + redirected);
            }
            if (quietFirst && response.getStatusCode() == 486 && invitations.get(plan.user) == plan) {
                plan.secondPending = true;
                System.out.println("PASS quiet 486");
                timer.schedule(() -> sendIncoming(plan, true, 0), 4, TimeUnit.SECONDS);
            } else if (quietFirst) System.out.println("FAIL quiet expected 486");
            return;
        }
        if (response.getStatusCode() != 200) return;
        SipURI target = plan.target;
        Request ack = newRequest(target == null ? leg.target : target, Request.ACK,
            (CallIdHeader)response.getHeader(CallIdHeader.NAME), leg.caller(), leg.recipient(),
            leg.fromTag(), ((ToHeader)response.getHeader(ToHeader.NAME)).getTag(), 1);
        provider.sendRequest(ack);
        if (!media.acks.compareAndSet(0, 1)) return;
        if (quietFirst) System.out.println("FAIL quiet expected 486");
        else if (!plan.user.equals("inbound")) System.out.println("PASS " + plan.user + " answered");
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
                        CodecOffer codec = null;
                        if (CodecOffer.ORDERS.containsKey(destination)) {
                            codec = CodecOffer.check(destination, req);
                            if (codec == null) {
                                provider.sendResponse(reply(req, 488));
                                return;
                            }
                        }
                        Media created = new Media("9007".equals(destination) || "9014".equals(destination),
                            events, path, codec);
                        if ("9014".equals(destination) && created.reports != null)
                            created.reports.reporter(Media.SSRC ^ 0x4d3a91c2);
                        sessions.put(id, created);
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
                    CodecOffer answer = media.codec;
                    if (reinvite && media.opusProbe != null) {
                        answer = CodecOffer.check(media.codec.scenario, req);
                        if (answer == null) {
                            provider.sendResponse(reply(req, 488));
                            return;
                        }
                    }
                    Response ok = reply(req, 200);
                    ok.addHeader(contact());
                    boolean badAnswer = reinvite && held && media.rejection == 200;
                    ok.setContent(badAnswer ? "invalid\r\n" : sdp(media, held, answer), headers.createContentTypeHeader("application","sdp"));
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
                        }, 6000, TimeUnit.MILLISECONDS);
                    } else {
                        if (media.opusProbe != null) media.opusProbe.offered(req, answer.payload, held);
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
                    if (current != null && current.opusProbe != null) current.opusProbe.ack(req);
                    if (current != null && current.path != null && current.path.late != null)
                        current.path.late.ack(req, provider);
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
            if (Request.INVITE.equals(cseq.getMethod())) incomingResponse(resp);
        } catch (Exception e) { System.err.println(e.getClass().getSimpleName() + " handling response"); }
    }
    @Override public void processTimeout(TimeoutEvent e) {
        if (e.isServerTransaction() || e.getTimeout() != Timeout.TRANSACTION) return;
        Request request = e.getClientTransaction().getRequest();
        if (!Request.INVITE.equals(request.getMethod())) return;
        String id = callId(request);
        Media media = sessions.get(id);
        if (media != null && media.incoming != null && media.acks.get() == 0 && sessions.remove(id, media))
            media.close();
    }
    @Override public void processIOException(IOExceptionEvent e) {}
    @Override public void processTransactionTerminated(TransactionTerminatedEvent e) {}
    @Override public void processDialogTerminated(DialogTerminatedEvent e) {}

    // Hold the first refresh success across a second network change. A duplicate
    // ACK for the current transaction must never count as an ACK for the old one.
    private static final class LateInvite {
        private Response previous;
        private Response latestResponse;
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
            if (latest < 0) {
                latest = sequence(response);
                latestResponse = response;
            }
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

        synchronized void ack(Request request, SipProvider provider) {
            if (!sameDialog(request) || (oldAck && newAck)) return;
            if (replayed && sequence(request) == sequence(previous)) oldAck = true;
            if (sequence(request) == latest) {
                newAck = true;
                // The current 2xx is acknowledged: its fresh UDP mapping is alive now.
                if (!replayed && latestResponse != null) {
                    try { replay(latestResponse, provider); }
                    catch (Exception e) { System.err.println("NET 9013 late response failed"); }
                }
            }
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
        private volatile int rtcpSsrc = Media.SSRC;

        Reports(DatagramSocket socket) { this.socket = socket; }
        void reporter(int ssrc) { rtcpSsrc = ssrc; }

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

        byte[] reply(ByteBuffer sr, int highest, int dlsr) {
            int lsr = sr.getInt(10); // Middle 32 bits of the 64-bit NTP timestamp.
            int lost = Math.min(0x7fffff, sr.getInt(20) >>> 3);
            return ByteBuffer.allocate(48)
                .putInt(0x81c90007).putInt(rtcpSsrc).putInt(sr.getInt(4))
                .putInt((32 << 24) | lost).putInt(highest).putInt(40).putInt(lsr).putInt(dlsr)
                .putInt(0x81ca0003).putInt(rtcpSsrc).put((byte)1).put((byte)4)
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

    // Compare the m= payload order, not the order of a=rtpmap declarations.
    // Only 9024 restricts the answer to PCMU regardless of client preference.
    private record CodecOffer(String scenario, int payload, String format, Map<Integer, String> answer) {
        private static final String PCMU = "PCMU/8000", PCMA = "PCMA/8000",
            OPUS = "opus/48000/2", G722 = "G722/8000";
        private static final Map<String, List<String>> ORDERS = Map.ofEntries(
            Map.entry("9020", List.of(PCMU, PCMA, OPUS, G722)),
            Map.entry("9021", List.of(PCMA, G722, PCMU, OPUS)),
            Map.entry("9022", List.of(OPUS, PCMU, G722)),
            Map.entry("9023", List.of(G722, OPUS, PCMA)),
            Map.entry("9024", List.of(OPUS, G722, PCMA, PCMU)),
            Map.entry("9025", List.of(OPUS)),
            Map.entry("9026", List.of(G722)),
            Map.entry("9027", List.of(OPUS, G722, PCMA, PCMU)),
            Map.entry("9028", List.of(PCMA, G722, PCMU, OPUS)),
            Map.entry("9029", List.of(OPUS)),
            Map.entry("9030", List.of(OPUS)));
        private static final Map<Integer, String> STATIC = Map.of(0, PCMU, 8, PCMA, 9, G722);

        static CodecOffer check(String scenario, Request request) {
            String display = ((FromHeader)request.getHeader(FromHeader.NAME)).getAddress().getDisplayName();
            // JAIN removes the surrounding quotes but keeps SIP quoted-pair escapes.
            String expected = switch (scenario) {
                case "9024", "9026", "9027", "9028", "9029", "9030" -> null;
                case "9025" -> "值班 \\\"A\\\" \\\\ Team";
                default -> "测试 Alice";
            };
            if (!Objects.equals(display, expected)) {
                System.out.println("FAIL INVITE " + scenario + " display");
                return null;
            }
            byte[] body = request.getRawContent();
            CodecOffer offer = body == null ? null : parse(scenario, new String(body, StandardCharsets.US_ASCII));
            if (offer == null) System.out.println("FAIL INVITE " + scenario + " codecs");
            return offer;
        }

        private static CodecOffer parse(String scenario, String sdp) {
            List<Integer> payloads = new ArrayList<>();
            Map<Integer, String> mappings = new HashMap<>();
            boolean audio = false;
            for (String line : sdp.split("\\R")) {
                if (line.startsWith("m=")) {
                    audio = line.startsWith("m=audio ");
                    if (!audio) continue;
                    String[] m = line.split("\\s+");
                    if (!payloads.isEmpty() || m.length < 4 || m[1].equals("0")) return null;
                    for (int i = 3; i < m.length; i++) {
                        if (!m[i].matches("[0-9]{1,3}")) return null;
                        int pt = Integer.parseInt(m[i]);
                        if (pt > 127 || payloads.contains(pt)) return null;
                        payloads.add(pt);
                    }
                } else if (audio && line.startsWith("a=rtpmap:")) {
                    String[] map = line.substring(9).split("\\s+");
                    if (map.length != 2 || !map[0].matches("[0-9]{1,3}")) return null;
                    int pt = Integer.parseInt(map[0]);
                    if (!payloads.contains(pt) || mappings.put(pt, map[1]) != null) return null;
                }
            }
            List<String> order = ORDERS.get(scenario);
            String selected = scenario.equals("9024") ? PCMU : order.getFirst();
            boolean reverse = scenario.equals("9027") || scenario.equals("9028");
            LinkedHashMap<Integer, String> answer = new LinkedHashMap<>();
            int index = 0, chosen = -1;
            for (int pt : payloads) {
                String format = mappings.getOrDefault(pt, STATIC.get(pt));
                if (format == null || (pt < 96 && !format.equalsIgnoreCase(STATIC.get(pt)))) return null;
                if (format.matches("(?i)telephone-event/(8000|48000)")) continue;
                if (index >= order.size() || !order.get(index++).equalsIgnoreCase(format)) return null;
                if (selected.equalsIgnoreCase(format)) chosen = pt;
                if (reverse || pt == chosen) answer.putFirst(pt, order.get(index - 1));
            }
            return index == order.size() && chosen >= 0 ? new CodecOffer(scenario, chosen, selected, answer) : null;
        }

        String formats() {
            StringJoiner pts = new StringJoiner(" ");
            StringBuilder maps = new StringBuilder();
            answer.forEach((pt, name) -> {
                pts.add(pt.toString());
                maps.append("a=rtpmap:").append(pt).append(' ').append(name).append("\r\n");
            });
            if (scenario.equals("9029") || scenario.equals("9030"))
                maps.append("a=fmtp:").append(payload).append(" maxplaybackrate=")
                    .append(scenario.equals("9029") ? 8000 : 48000).append("\r\n");
            return pts + "\r\n" + maps + "a=ptime:20\r\n";
        }

        void confirmed(int received) {
            if (received != payload) System.out.println("FAIL INVITE " + scenario + " RTP");
            else System.out.println("PASS INVITE " + scenario + " " + format.substring(0, format.indexOf('/')));
        }
    }

    // Opus always uses a 48 kHz RTP clock. Only the actual packet TOC proves
    // the encoded bandwidth. Start a fresh run after each acknowledged offer.
    private static final class OpusProbe {
        private final CodecOffer offer;
        private final String scenario;
        private long cseq = -1;
        private String fromTag;
        private int payload, sent, run, source, sequence, timestamp;
        private boolean held, acknowledged, initial, holdSeen, resumed, failed;

        OpusProbe(CodecOffer offer) {
            this.offer = offer;
            this.scenario = offer.scenario;
        }

        synchronized void offered(Request request, int pt, boolean hold) {
            long next = ((CSeqHeader)request.getHeader(CSeqHeader.NAME)).getSeqNumber();
            if (next <= cseq) return;
            cseq = next;
            fromTag = ((FromHeader)request.getHeader(FromHeader.NAME)).getTag();
            payload = pt;
            held = hold;
            acknowledged = false;
            run = 0;
        }

        synchronized void ack(Request request) {
            if (acknowledged || cseq != ((CSeqHeader)request.getHeader(CSeqHeader.NAME)).getSeqNumber() ||
                !Objects.equals(fromTag, ((FromHeader)request.getHeader(FromHeader.NAME)).getTag()) ||
                !tag(request).equals(((ToHeader)request.getHeader(ToHeader.NAME)).getTag())) return;
            acknowledged = true;
            if (held && initial && !failed && !holdSeen && scenario.equals("9030")) {
                holdSeen = true;
                System.out.println("PASS OPUS 9030 held");
            }
        }

        private static int configuration(ByteBuffer rtp) {
            int flags = rtp.get(0) & 255, end = rtp.limit();
            if ((flags & 0xc0) != 0x80) return -1;
            if ((flags & 0x20) != 0) {
                int padding = rtp.get(end - 1) & 255;
                if (padding == 0) return -1;
                end -= padding;
            }
            int pos = 12 + 4 * (flags & 15);
            if ((flags & 0x10) != 0) {
                if (pos + 4 > end) return -1;
                pos += 4 + Short.toUnsignedInt(rtp.getShort(pos + 2)) * 4;
            }
            // Ignore empty payloads and TOC-only packets.
            return pos + 1 < end ? (rtp.get(pos) & 255) >>> 3 : -1;
        }

        synchronized void echo(DatagramSocket socket, DatagramPacket packet) throws IOException {
            if (held || !acknowledged || (packet.getData()[1] & 127) != payload) return;
            ByteBuffer rtp = ByteBuffer.wrap(packet.getData(), 0, packet.getLength());
            int config = configuration(rtp);
            if (config < 0) { run = 0; return; }
            int ssrc = rtp.getInt(8), seq = Short.toUnsignedInt(rtp.getShort(2)), stamp = rtp.getInt(4);
            rtp.putShort(2, (short)++sent).putInt(8, ~ssrc);
            socket.send(packet);

            // RFC 6716 Table 2. Configurations 4..7 are medium band, so they
            // satisfy neither scenario. Count only contiguous 20 ms frames.
            boolean narrow = config <= 3 || (config >= 16 && config <= 19);
            boolean wide = (config >= 8 && config <= 15) || config >= 20;
            if (failed) return;
            if (scenario.equals("9029") ? !narrow : !wide) {
                failed = true;
                System.out.println("FAIL OPUS " + scenario + " bandwidth");
                return;
            }
            if (ssrc != source || ((seq - sequence) & 65535) != 1 || stamp - timestamp != 960) run = 0;
            source = ssrc;
            sequence = seq;
            timestamp = stamp;
            if (++run != 5) return;
            if (!initial) {
                initial = true;
                offer.confirmed(payload);
                System.out.println(narrow ? "PASS OPUS 9029 narrow" : "PASS OPUS 9030 wide");
            } else if (holdSeen && !resumed) {
                resumed = true;
                System.out.println("PASS OPUS 9030 resumed wide");
            }
        }
    }

    private static class Media {
        private static final int SSRC = 0x2a931580;
        // Controlled downlink burstiness for local audio buffer checks (-Dburst=<ms>).
        private static final int BURST_MS = Integer.getInteger("burst", 0);
        private record Burst(byte[] data, InetSocketAddress target) {}
        private final DatagramSocket socket;
        private final Reports reports;
        private final EventCheck events;
        private final PathTest path;
        private final CodecOffer codec;
        private final OpusProbe opusProbe;
        private Incoming incoming;
        private final AtomicInteger version = new AtomicInteger();
        private volatile long finalResponse;
        private volatile int swapIndex;
        private volatile int rejection;
        private volatile boolean invalidAnswer;
        private volatile boolean repeatAnswer;
        private final AtomicInteger acks = new AtomicInteger();
        Media() throws IOException { this(false, null, null, null); }

        Media(boolean quality, EventCheck events, PathTest path, CodecOffer codec) throws IOException {
            this.events = events;
            this.path = path;
            this.codec = codec;
            opusProbe = codec != null && (codec.scenario.equals("9029") || codec.scenario.equals("9030"))
                ? new OpusProbe(codec) : null;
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
            ConcurrentLinkedQueue<Burst> bursts = new ConcurrentLinkedQueue<>();
            if (BURST_MS > 0) Thread.startVirtualThread(() -> {
                try {
                    while (!socket.isClosed()) {
                        Thread.sleep(BURST_MS);
                        Burst burst;
                        while ((burst = bursts.poll()) != null) {
                            socket.send(new DatagramPacket(burst.data(), burst.data().length, burst.target()));
                        }
                    }
                } catch (Exception ignored) { }
            });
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
                long audioCount = 0, gapsOver50 = 0, maxGap = 0, badTs = 0, badSeq = 0;
                long lastArrival = 0, firstArrival = 0;
                int lastTs = 0, lastSeq = -1, expectedDelta = 0;
                boolean haveTs = false;
                try (socket) {
                    while (!socket.isClosed()) {
                        DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
                        socket.receive(packet);
                        if (!packet.getAddress().isLoopbackAddress() || packet.getLength()<12) continue;
                        if (opusProbe != null) {
                            opusProbe.echo(socket, packet);
                            continue;
                        }
                        if (path != null && ((packet.getData()[0] & 0xc0) != 0x80 ||
                            (packet.getData()[1] & 127) != 0 || packet.getLength() == 12)) continue;
                        if (events != null || codec != null) {
                            ByteBuffer rtpFrame = ByteBuffer.wrap(packet.getData(), 0, packet.getLength());
                            if (events != null) events.accept(rtpFrame);
                            int pt = rtpFrame.get(1) & 127;
                            boolean audio = events != null ? pt == events.opus : codec.answer.containsKey(pt);
                            // Mirror only negotiated audio frames, with an independent SSRC and
                            // sequence counter. Never echo keypad events or retain media.
                            if ((rtpFrame.get(0) & 0xc0) == 0x80 && audio &&
                                packet.getLength() > 12) {
                                if (codec != null) {
                                    long now = System.nanoTime();
                                    if (firstArrival == 0) firstArrival = now;
                                    if (lastArrival != 0) {
                                        long gap = TimeUnit.NANOSECONDS.toMillis(now - lastArrival);
                                        if (gap > maxGap) maxGap = gap;
                                        if (gap > 50) ++gapsOver50;
                                        if (gap > 29) System.out.println("GAP " + codec.scenario +
                                            " at=" + TimeUnit.NANOSECONDS.toMillis(now - firstArrival) +
                                            "ms gap=" + gap + "ms n=" + audioCount);
                                    }
                                    lastArrival = now;
                                    int ts = rtpFrame.getInt(4);
                                    int gotSeq = rtpFrame.getShort(2) & 0xffff;
                                    if (lastSeq >= 0 && ((gotSeq - lastSeq) & 0xffff) != 1) ++badSeq;
                                    lastSeq = gotSeq;
                                    if (haveTs) {
                                        int delta = ts - lastTs;
                                        if (expectedDelta == 0) expectedDelta = delta;
                                        else if (delta != expectedDelta) {
                                            ++badTs;
                                            System.out.println("BADTS " + codec.scenario +
                                                " at=" + TimeUnit.NANOSECONDS.toMillis(now - firstArrival) +
                                                "ms delta=" + delta + " expected=" + expectedDelta +
                                                " seq=" + gotSeq);
                                        }
                                    }
                                    lastTs = ts;
                                    haveTs = true;
                                    ++audioCount;
                                }
                                rtpFrame.putShort(2, (short)++seq).putInt(8, ~rtpFrame.getInt(8));
                                if (codec != null && BURST_MS > 0) {
                                    byte[] copy = java.util.Arrays.copyOf(packet.getData(), packet.getLength());
                                    bursts.add(new Burst(copy, new InetSocketAddress(packet.getAddress(), packet.getPort())));
                                } else {
                                    socket.send(packet);
                                }
                                if (codec != null && seq == 1) codec.confirmed(pt);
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
                finally {
                    if (codec != null && audioCount > 0) {
                        System.out.println("PEER " + codec.scenario + " audio=" + audioCount +
                            " maxGapMs=" + maxGap + " gapsOver50ms=" + gapsOver50 +
                            " badTs=" + badTs + " expectedDelta=" + expectedDelta + " badSeq=" + badSeq);
                    }
                    close();
                }
            });
        }

        void close() {
            socket.close();
            if (reports != null) reports.socket.close();
        }
    }

    public static void main(String[] args) throws Exception { new LocalPeer(); }
}
