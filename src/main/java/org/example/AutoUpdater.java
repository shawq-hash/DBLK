package org.example;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.concurrent.*;

public class AutoUpdater {

    public static void startAutoUpdateCheck(String owner, String repo, String currentVersion) {

        ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "auto-updater");
            t.setDaemon(true);
            return t;
        });

        ex.submit(() -> {
            try {
                var info = UpdateChecker.checkGitHubLatest(owner, repo);

                if (!UpdateChecker.isNewer(info.latestTag, currentVersion)) {
                    return; // latest already
                }

                Path installer = downloadToTemp(info.downloadUrl, info.assetName);

                // silent MSI install
                new ProcessBuilder("msiexec", "/i", installer.toString(), "/qn", "/norestart")
                        .start();

                // exit app so MSI can replace files
                System.exit(0);

            } catch (Exception ignored) {
                // Silent by your request.
                // If you want later: log to file.
            }
        });

        ex.shutdown();
    }

    private static Path downloadToTemp(String url, String fileName) throws IOException {
        Path out = Paths.get(System.getProperty("java.io.tmpdir")).resolve(fileName);

        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setRequestMethod("GET");
        con.setRequestProperty("User-Agent", "DBLK-Updater");

        try (InputStream in = con.getInputStream()) {
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }

        return out;
    }
}
