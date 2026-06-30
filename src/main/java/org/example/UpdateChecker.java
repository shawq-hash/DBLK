package org.example;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;

public class UpdateChecker {

    public static class UpdateInfo {
        public final String latestTag;   // v1.0.1
        public final String assetName;   // DBLK-Setup-1.0.1.msi
        public final String downloadUrl; // browser_download_url

        public UpdateInfo(String latestTag, String assetName, String downloadUrl) {
            this.latestTag = latestTag;
            this.assetName = assetName;
            this.downloadUrl = downloadUrl;
        }
    }

    public static UpdateInfo checkGitHubLatest(String owner, String repo) throws IOException {
        String api = "https://api.github.com/repos/" + owner + "/" + repo + "/releases/latest";

        HttpURLConnection con = (HttpURLConnection) new URL(api).openConnection();
        con.setRequestMethod("GET");
        con.setRequestProperty("Accept", "application/vnd.github+json");
        con.setRequestProperty("User-Agent", "DBLK-Updater");

        if (con.getResponseCode() != 200) {
            throw new IOException("GitHub API HTTP " + con.getResponseCode());
        }

        String json;
        try (InputStream in = con.getInputStream()) {
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        String tag = match1(json, "\"tag_name\"\\s*:\\s*\"([^\"]+)\"");
        if (tag == null) throw new IOException("Cannot read tag_name");

        // take first MSI asset
        Pattern p = Pattern.compile(
                "\"name\"\\s*:\\s*\"([^\"]+\\.msi)\"[\\s\\S]*?\"browser_download_url\"\\s*:\\s*\"([^\"]+)\"",
                Pattern.CASE_INSENSITIVE
        );
        Matcher m = p.matcher(json);
        if (!m.find()) throw new IOException("No .msi asset found in latest release");

        return new UpdateInfo(tag, m.group(1), m.group(2));
    }

    private static String match1(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    public static boolean isNewer(String latestTag, String currentVersion) {
        String a = latestTag.startsWith("v") ? latestTag.substring(1) : latestTag;
        return compareSemver(a, currentVersion) > 0;
    }

    private static int compareSemver(String a, String b) {
        int[] x = parse3(a);
        int[] y = parse3(b);
        for (int i = 0; i < 3; i++) {
            if (x[i] != y[i]) return Integer.compare(x[i], y[i]);
        }
        return 0;
    }

    private static int[] parse3(String v) {
        String[] parts = v.split("\\.");
        int[] r = new int[]{0,0,0};
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try { r[i] = Integer.parseInt(parts[i].replaceAll("[^0-9]", "")); }
            catch (Exception ignored) {}
        }
        return r;
    }
}
