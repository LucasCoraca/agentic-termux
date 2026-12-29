package com.termux.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * A tunnel on this phone for Claude Code's connections. Claude Code's Linux build looks names
 * up by asking the DNS servers in a resolv.conf directly, which a VPN, private DNS or the
 * network can refuse; Android's own resolver is what works. Claude Code is pointed at this
 * (HTTPS_PROXY), asks it to connect to a host, and the name is looked up the Android way.
 *
 * It only passes encrypted bytes along: what Claude Code sends, its sign-in included, is TLS
 * between it and the server, and nothing here can read it.
 */
public final class AgentClaudeProxy {

    private static ServerSocket sServer;

    private AgentClaudeProxy() {
    }

    /** Starts the tunnel if it is not running and returns its port, or -1 if it cannot listen. */
    public static synchronized int start() {
        if (sServer != null && !sServer.isClosed()) {
            return sServer.getLocalPort();
        }
        try {
            final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            sServer = server;
            Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        final Socket client = server.accept();
                        Thread t = new Thread(() -> serve(client), "claude-tunnel");
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException e) {
                        break;
                    }
                }
            }, "claude-tunnel-accept");
            accept.setDaemon(true);
            accept.start();
            return server.getLocalPort();
        } catch (IOException e) {
            android.util.Log.w("AgentClaudeProxy", "cannot listen", e);
            return -1;
        }
    }

    private static void serve(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(30_000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            // The request head: "CONNECT host:port HTTP/1.1" and headers, up to an empty line.
            StringBuilder head = new StringBuilder();
            while (head.length() < 8192 && head.indexOf("\r\n\r\n") < 0) {
                int b = in.read();
                if (b < 0) {
                    return;
                }
                head.append((char) b);
            }
            String[] first = head.toString().split("\r\n", 2)[0].split(" ");
            if (first.length < 2 || !"CONNECT".equalsIgnoreCase(first[0])) {
                out.write("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            int colon = first[1].lastIndexOf(':');
            String host = colon > 0 ? first[1].substring(0, colon) : first[1];
            int port = colon > 0 ? Integer.parseInt(first[1].substring(colon + 1)) : 443;
            if (port != 443) {
                out.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            upstream = new Socket();
            upstream.connect(new InetSocketAddress(host, port), 20_000); // Looked up by Android here.
            out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            client.setSoTimeout(0);
            final Socket up = upstream;
            Thread back = new Thread(() -> pump(up, client), "claude-tunnel-back");
            back.setDaemon(true);
            back.start();
            pump(client, upstream);
        } catch (IOException | RuntimeException e) {
            try {
                client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            } catch (IOException ignored) {
            }
        } finally {
            close(client);
            close(upstream);
        }
    }

    private static void pump(Socket from, Socket to) {
        byte[] buffer = new byte[16384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            for (int n; (n = in.read(buffer)) >= 0; ) {
                out.write(buffer, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            close(from);
            close(to);
        }
    }

    private static void close(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
