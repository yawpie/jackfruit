package app.mapleconnect.remote;

import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class Remote {
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern IPV4 = Pattern.compile("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}");
    private static final int MAX_RESPONSE = 512 * 1024;

    static final class HttpError extends IOException {
        final int status;

        HttpError(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    private final String host;
    private final int port;
    private final String fingerprint;
    private final String token;
    private final SSLSocketFactory sockets;

    private Remote(String host, int port, String fingerprint, String token) {
        if (host == null || !IPV4.matcher(host).matches() || port < 1 || port > 65535
                || fingerprint == null || !FINGERPRINT.matcher(fingerprint).matches()
                || token != null && !TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("Invalid Maple Connect endpoint");
        }
        for (String octet : host.split("\\.")) {
            if (Integer.parseInt(octet) > 255) {
                throw new IllegalArgumentException("Invalid IPv4 address");
            }
        }
        this.host = host;
        this.port = port;
        this.fingerprint = fingerprint;
        this.token = token;
        sockets = pinnedSockets(fingerprint);
    }

    static Remote pair(String qr) throws IOException, JSONException {
        String[] parts = qr.split(":", -1);
        if (parts.length != 6 || !parts[0].equals("maple-connect") || !parts[1].equals("1")
                || !parts[3].matches("[0-9]{1,5}") || !TOKEN.matcher(parts[5]).matches()) {
            throw new IllegalArgumentException("Invalid Maple Connect QR");
        }
        Remote endpoint = new Remote(parts[2], Integer.parseInt(parts[3]), parts[4], null);
        JSONObject response = endpoint.request("/v1/pair", new JSONObject().put("code", parts[5]));
        return new Remote(endpoint.host, endpoint.port, endpoint.fingerprint, response.getString("token"));
    }

    static Remote restore(SharedPreferences preferences) {
        String token = preferences.getString("token", null);
        if (token == null) {
            return null;
        }
        try {
            return new Remote(preferences.getString("host", null), preferences.getInt("port", 0),
                    preferences.getString("pin", null), token);
        } catch (IllegalArgumentException error) {
            preferences.edit().clear().apply();
            return null;
        }
    }

    void save(SharedPreferences preferences) {
        preferences.edit().putString("host", host).putInt("port", port)
                .putString("pin", fingerprint).putString("token", token).apply();
    }

    String address() {
        return host + ":" + port;
    }

    JSONObject state() throws IOException, JSONException {
        return request("/v1/state", null);
    }

    void command(String name, String query, boolean local) throws IOException, JSONException {
        JSONObject body = new JSONObject().put("name", name);
        if (query != null) {
            body.put("query", query).put("local", local);
        }
        request("/v1/command", body);
    }

    private JSONObject request(String path, JSONObject body) throws IOException, JSONException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL("https", host, port, path)
                .openConnection(Proxy.NO_PROXY);
        connection.setSSLSocketFactory(sockets);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(18000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Connection", "close");
        if (token != null) {
            connection.setRequestProperty("Authorization", "Bearer " + token);
        }
        try {
            if (body != null) {
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(data.length);
                try (java.io.OutputStream output = connection.getOutputStream()) {
                    output.write(data);
                }
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new HttpError(status);
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > MAX_RESPONSE) {
                        throw new IOException("Oversized response");
                    }
                    bytes.write(buffer, 0, count);
                }
                return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static SSLSocketFactory pinnedSockets(String fingerprint) {
        byte[] expected = new byte[32];
        for (int index = 0; index < expected.length; index++) {
            expected[index] = (byte) Integer.parseInt(fingerprint.substring(index * 2, index * 2 + 2), 16);
        }
        X509TrustManager trust = new X509TrustManager() {
            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("Missing bridge certificate");
                }
                try {
                    byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(expected, actual)) {
                        throw new CertificateException("Bridge certificate changed");
                    }
                    chain[0].checkValidity();
                } catch (NoSuchAlgorithmException error) {
                    throw new CertificateException(error);
                }
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client authentication is unsupported");
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trust}, null);
            return context.getSocketFactory();
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }
}
