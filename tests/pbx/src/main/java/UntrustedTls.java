import java.net.*;
import javax.net.ssl.*;
import java.io.IOException;

/** Loopback negative control. No SIP or credential bytes should ever reach this service. */
public final class UntrustedTls {
    public static void main(String[] args) throws IOException {
        System.setProperty("javax.net.ssl.keyStore", args[0]);
        System.setProperty("javax.net.ssl.keyStorePassword", "fixture-only");
        SSLServerSocketFactory factory = (SSLServerSocketFactory)SSLServerSocketFactory.getDefault();
        try (ServerSocket listener = factory.createServerSocket(15089, 1, InetAddress.getByName("127.0.0.1"))) {
            System.out.println("Ready");
            try (SSLSocket connection = (SSLSocket)listener.accept()) {
                connection.setSoTimeout(10000);
                connection.setEnabledProtocols(new String[]{"TLSv1.2"});
                connection.startHandshake();
                throw new AssertionError("Untrusted local certificate accepted");
            } catch (SSLHandshakeException error) {
                System.out.println("Rejected TLS handshake: " + error.getMessage());
            }
        }
    }
}
