package dev.xaeromapsync;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class AtlasTransport {
    private static final String API_HOST = "mine.chai69.lol";
    static final String ENDPOINT = "https://" + API_HOST + "/mapsync/v1/";
    private static final String TARGET = API_HOST + ":443";
    private static final int CONNECT_TIMEOUT = 5000;
    private static final int READ_TIMEOUT = 25000;
    private static final HttpClient DIRECT = build(null);
    private static String configured;
    private static HttpClient proxied;
    private static ServerSocket listener;

    static synchronized HttpClient client() throws IOException {
        var settings = AtlasSettings.current();
        String own = settings.proxyEnabled() ? settings.proxyAddress().trim() : "";
        // Without a player's own proxy, Atlas traffic goes through the built-in one and never straight out.
        String selection = own.isEmpty() ? AtlasDefaultProxy.address() : own;
        if (selection == null) {
            releaseProxy();
            return DIRECT;
        }
        if (selection.equals(configured) && !listener.isClosed()) return proxied;
        AtlasProxy proxy;
        try {
            proxy = AtlasProxy.parse(selection);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid Atlas proxy address", ex);
        }
        releaseProxy();
        // Keep Minecraft's HTTP and SOCKS settings untouched. This bridge only accepts Atlas API tunnels.
        listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        var address = new InetSocketAddress(listener.getInetAddress(), listener.getLocalPort());
        ServerSocket server = listener;
        Thread.ofVirtual().name("Atlas proxy listener").start(() -> accept(server, proxy));
        proxied = build(address);
        configured = selection;
        return proxied;
    }

    private static HttpClient build(InetSocketAddress proxy) {
        return HttpClient.newBuilder().connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT))
                .proxy(ProxySelector.of(proxy)).build();
    }

    private static void releaseProxy() {
        if (listener == null) return;
        close(listener);
        proxied.shutdown();
        listener = null;
        configured = null;
        proxied = null;
    }

    private static void accept(ServerSocket server, AtlasProxy proxy) {
        var slots = new Semaphore(8);
        while (!server.isClosed()) {
            try {
                Socket client = server.accept();
                if (!slots.tryAcquire()) {
                    close(client);
                    continue;
                }
                Thread.ofVirtual().name("Atlas proxy tunnel").start(() -> {
                    try (client) {
                        tunnel(client, proxy);
                    } catch (IOException ignored) {
                        // The HTTP client receives an error and applies its normal retry schedule.
                    } finally {
                        slots.release();
                    }
                });
            } catch (IOException ex) {
                close(server);
            }
        }
    }

    private static void tunnel(Socket client, AtlasProxy proxy) throws IOException {
        client.setSoTimeout(CONNECT_TIMEOUT);
        String line = headers(client.getInputStream());
        if (!line.equals("CONNECT " + TARGET + " HTTP/1.1")) {
            reply(client, "403 Forbidden");
            return;
        }
        Socket upstream;
        try {
            upstream = connect(proxy);
        } catch (IOException ex) {
            reply(client, "502 Bad Gateway");
            return;
        }
        try (upstream) {
            reply(client, "200 Connection Established");
            client.setSoTimeout(READ_TIMEOUT);
            Thread.startVirtualThread(() -> transfer(client, upstream));
            transfer(upstream, client);
        }
    }

    private static Socket connect(AtlasProxy proxy) throws IOException {
        Socket socket = new Socket(Proxy.NO_PROXY);
        try {
            socket.connect(new InetSocketAddress(proxy.host(), proxy.port()), CONNECT_TIMEOUT);
            socket.setSoTimeout(READ_TIMEOUT);
            if (proxy.scheme().equals("https")) {
                var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                var tls = (SSLSocket) factory.createSocket(socket, proxy.host(), proxy.port(), true);
                var parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                socket = tls;
            }
            if (proxy.scheme().equals("socks5")) connectSocks(socket, proxy);
            else connectHttp(socket, proxy);
            return socket;
        } catch (IOException | RuntimeException ex) {
            close(socket);
            throw ex;
        }
    }

    private static void connectHttp(Socket socket, AtlasProxy proxy) throws IOException {
        String authorization = "";
        if (proxy.user() != null) {
            byte[] credentials = (proxy.user() + ":" + proxy.password()).getBytes(StandardCharsets.UTF_8);
            authorization = "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString(credentials) + "\r\n";
        }
        send(socket, "CONNECT " + TARGET + " HTTP/1.1\r\nHost: " + TARGET + "\r\n" + authorization + "\r\n");
        if (!headers(socket.getInputStream()).matches("HTTP/1\\.[01] 200(?: .*)?")) {
            throw new IOException("Atlas HTTP proxy refused the tunnel");
        }
    }

    private static void connectSocks(Socket socket, AtlasProxy proxy) throws IOException {
        var out = socket.getOutputStream();
        var in = new DataInputStream(socket.getInputStream());
        byte method = (byte) (proxy.user() == null ? 0 : 2);
        out.write(new byte[]{5, 1, method});
        if (in.readUnsignedByte() != 5 || in.readUnsignedByte() != method) {
            throw new IOException("Atlas SOCKS proxy refused authentication");
        }
        if (method == 2) {
            byte[] user = proxy.user().getBytes(StandardCharsets.UTF_8);
            byte[] password = proxy.password().getBytes(StandardCharsets.UTF_8);
            if (user.length > 255 || password.length > 255) throw new IOException("SOCKS credentials are too long");
            out.write(new byte[]{1, (byte) user.length});
            out.write(user);
            out.write(password.length);
            out.write(password);
            if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != 0) throw new IOException("Atlas SOCKS login failed");
        }
        byte[] destination = API_HOST.getBytes(StandardCharsets.US_ASCII);
        out.write(new byte[]{5, 1, 0, 3, (byte) destination.length});
        out.write(destination);
        out.write(new byte[]{1, (byte) 187});
        if (in.readUnsignedByte() != 5 || in.readUnsignedByte() != 0 || in.readUnsignedByte() != 0) {
            throw new IOException("Atlas SOCKS proxy refused the tunnel");
        }
        int addressLength = switch (in.readUnsignedByte()) {
            case 1 -> 4;
            case 3 -> in.readUnsignedByte();
            case 4 -> 16;
            default -> throw new IOException("Invalid Atlas SOCKS response");
        };
        in.skipNBytes(addressLength + 2);
    }

    private static String headers(InputStream in) throws IOException {
        var first = new ByteArrayOutputStream();
        int end = 0;
        boolean firstLine = true;
        for (int i = 0; i < 16384; i++) {
            int value = in.read();
            if (value == -1) break;
            if (value == '\n') firstLine = false;
            if (firstLine && value != '\r') first.write(value);
            end = (end << 8) | value;
            if (end == 0x0d0a0d0a) return first.toString(StandardCharsets.US_ASCII);
        }
        throw new IOException("Invalid Atlas proxy headers");
    }

    private static void reply(Socket socket, String status) throws IOException {
        send(socket, "HTTP/1.1 " + status + "\r\n\r\n");
    }

    private static void send(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static void transfer(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException ignored) {
        } finally {
            close(from);
            close(to);
        }
    }

    private static void close(java.io.Closeable resource) {
        try {
            resource.close();
        } catch (IOException ignored) {
        }
    }
}
