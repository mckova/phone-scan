package il.phonescan.app;

import il.phonescan.core.LocalFiles;
import il.spacescan.core.RelayUploader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Same cloud API as the add-on path (space-scan pipeline/spacescan/cloud/api.py):
 * POST /v1/scans (light bundle) then PUT /v1/scans/{id}/uploads/{name}?offset=N for each heavy file, in the
 * shared priority order (sweeps first, video last). Files are deleted from the phone only when the cloud
 * reports them verified. Run off the UI thread; safe to call again after a network drop (it resumes).
 */
final class CloudClient implements RelayUploader.Cloud {
    private final String base;
    private final String token;

    CloudClient(String base, String token) { this.base = base.replaceAll("/+$", ""); this.token = token; }

    /** Returns the cloud scan id. */
    String postBundle(File bundle) throws IOException, JSONException {
        HttpURLConnection c = open("POST", "/v1/scans");
        c.setFixedLengthStreamingMode(bundle.length());
        try (OutputStream o = c.getOutputStream()) { Files.copy(bundle.toPath(), o); }
        JSONObject r = new JSONObject(body(c));
        return r.getString("scan_id");
    }

    RelayUploader.Result uploadFiles(String scanId, File filesRoot) {
        RelayUploader up = new RelayUploader(new LocalFiles(filesRoot), this, 1 << 20);
        return up.run(f -> new RelayUploader.Route(scanId, f.getName()), 2, (n, done, size) -> kotlin.Unit.INSTANCE);
    }

    @Override public RelayUploader.CloudState state(String scanId, String name) {
        try {
            HttpURLConnection c = open("GET", "/v1/scans/" + scanId + "/uploads/" + path(name));
            if (c.getResponseCode() == 404) return new RelayUploader.CloudState(0, false);
            return parse(body(c));
        } catch (IOException e) {
            throw CloudClient.<RuntimeException>sneaky(e);
        } catch (JSONException e) { throw new RuntimeException(e); }
    }

    /** Kotlin's RelayUploader expects Conflict / Rejected / IOException as thrown; Java needs them unchecked here. */
    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T sneaky(Throwable t) throws T { throw (T) t; }

    @Override public RelayUploader.CloudState put(String scanId, String name, long offset, byte[] data) {
        try {
            HttpURLConnection c = open("PUT", "/v1/scans/" + scanId + "/uploads/" + path(name) + "?offset=" + offset);
            c.setFixedLengthStreamingMode(data.length);
            try (OutputStream o = c.getOutputStream()) { o.write(data); }
            int code = c.getResponseCode();
            if (code == 409) {
                JSONObject d = new JSONObject(read(c.getErrorStream())).getJSONObject("detail");
                throw CloudClient.<RuntimeException>sneaky(new RelayUploader.Conflict(d.getLong("received")));
            }
            if (code == 422) throw CloudClient.<RuntimeException>sneaky(new RelayUploader.Rejected(read(c.getErrorStream())));
            return parse(body(c));
        } catch (IOException e) {
            throw CloudClient.<RuntimeException>sneaky(e); // an IOException makes RelayUploader keep the file and stop this run
        } catch (JSONException e) { throw new RuntimeException(e); }
    }

    private HttpURLConnection open(String method, String p) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + p).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setConnectTimeout(15_000);
        c.setReadTimeout(120_000);
        if (!method.equals("GET")) c.setDoOutput(true);
        return c;
    }

    private static RelayUploader.CloudState parse(String s) throws JSONException {
        JSONObject j = new JSONObject(s);
        return new RelayUploader.CloudState(j.optLong("received", 0), j.optBoolean("verified", false));
    }

    private static String path(String name) throws java.io.UnsupportedEncodingException {
        StringBuilder b = new StringBuilder();
        for (String part : name.split("/")) {
            if (b.length() > 0) b.append('/');
            b.append(URLEncoder.encode(part, "UTF-8").replace("+", "%20"));
        }
        return b.toString();
    }

    private static String body(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        if (code >= 400) throw new IOException("HTTP " + code + ": " + read(c.getErrorStream()));
        return read(c.getInputStream());
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = i.read(b)) > 0; ) o.write(b, 0, n);
            return o.toString(StandardCharsets.UTF_8.name());
        }
    }
}
