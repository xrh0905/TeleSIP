import java.net.*;
import javax.net.ssl.*;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Loopback-only control. A self-signed registrar should be reachable only after explicit opt-in. */
public final class UntrustedTls {
    private static void register(SSLSocket connection) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
        int transactions = 0;
        String request;
        while ((request = reader.readLine()) != null) {
            if (request.isEmpty()) continue;
            if (!request.startsWith("REGISTER ")) throw new IOException("Expected REGISTER");
            var response = new StringBuilder("SIP/2.0 200 OK\r\n");
            for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
                String key = line.substring(0, line.indexOf(':')).toLowerCase(java.util.Locale.ROOT);
                switch (key) {
                    case "via", "from", "call-id", "cseq", "contact" -> response.append(line).append("\r\n");
                    case "to" -> response.append(line).append(";tag=lab\r\n");
                    case "authorization", "proxy-authorization" -> throw new IOException("No credentials expected");
                }
            }
            response.append("Expires: 120\r\nContent-Length: 0\r\n\r\n");
            connection.getOutputStream().write(response.toString().getBytes(StandardCharsets.US_ASCII));
            connection.getOutputStream().flush();
            transactions++;
        }
        if (transactions == 0) throw new IOException("Missing REGISTER");
        System.out.println("TLS registration received");
    }

    public static void main(String[] args) throws IOException {
        boolean allow = args.length > 1 && "opt-in".equals(args[1]);
        System.setProperty("javax.net.ssl.keyStore", args[0]);
        System.setProperty("javax.net.ssl.keyStorePassword", "fixture-only");
        SSLServerSocketFactory factory = (SSLServerSocketFactory)SSLServerSocketFactory.getDefault();
        try (ServerSocket listener = factory.createServerSocket(15089, 1, InetAddress.getByName("127.0.0.1"))) {
            System.out.println("Ready");
            try (SSLSocket connection = (SSLSocket)listener.accept()) {
                connection.setSoTimeout(10000);
                connection.setEnabledProtocols(new String[]{"TLSv1.2"});
                connection.startHandshake();
                if (!allow) throw new AssertionError("Untrusted local certificate accepted");
                register(connection);
            } catch (SSLHandshakeException error) {
                if (allow) throw error;
                System.out.println("Rejected TLS handshake: " + error.getMessage());
            }
        }
    }
}
