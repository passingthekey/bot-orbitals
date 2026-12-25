package me.jskat.homebasebotorbitals;

import java.io.File;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitTask;

/**
 * Auto-updater for HomebaseBotOrbitals.
 *
 * Default manifest URL (GitHub Releases):
 *   https://github.com/passingthekey/bot-orbitals/releases/latest/download/update.json
 *
 * config.yml:
 *   updates:
 *     enabled: true
 *     url: "https://github.com/passingthekey/bot-orbitals/releases/latest/download/update.json"
 *     interval-minutes: 10
 *     auto-download: true
 *
 * Manifest format (see update.example.json in passingthekey/bot-orbitals):
 *   { "version": "1.0.1", "download": "https://.../HomebaseBotOrbitals-1.0.1.jar",
 *     "sha256": "<64 hex>", "notes": "..." }
 *
 * A newer version is downloaded (SHA-256 verified when present) into
 * plugins/update/<this jar name>, which Paper installs on the next restart.
 */
final class Updater {
    static final String DEFAULT_URL = "https://github.com/passingthekey/bot-orbitals/releases/latest/download/update.json";
    private static final Pattern VERSION_PATTERN = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern DOWNLOAD_PATTERN = Pattern.compile("\"download\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SHA_PATTERN = Pattern.compile("\"sha256\"\\s*:\\s*\"([0-9a-fA-F]{64})\"");

    private final BotOrbitalsPlugin plugin;
    private final HttpClient client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(10))
        .build();
    private BukkitTask task;
    private volatile boolean busy;

    Updater(BotOrbitalsPlugin plugin) {
        this.plugin = plugin;
    }

    void reload() {
        this.stop();
        if (!this.plugin.getConfig().getBoolean("updates.enabled", true)) {
            return;
        }
        String url = this.manifestUrl();
        if (url == null || url.trim().isEmpty()) {
            return;
        }
        long interval = Math.max(1L, Math.min(10080L, this.plugin.getConfig().getLong("updates.interval-minutes", 10L)));
        this.task = Bukkit.getScheduler().runTaskTimerAsynchronously(this.plugin, this::check, 20L * 30L, 20L * 60L * interval);
        this.plugin.getLogger().info("Update checks are on (" + url.trim() + ", every " + interval + " min).");
    }

    void stop() {
        if (this.task != null) {
            this.task.cancel();
            this.task = null;
        }
    }

    void checkNow() {
        if (this.plugin.isEnabled()) {
            Bukkit.getScheduler().runTaskAsynchronously(this.plugin, this::check);
        }
    }

    private String manifestUrl() {
        String url = this.plugin.getConfig().getString("updates.url", DEFAULT_URL);
        if (url == null || url.trim().isEmpty()) {
            url = DEFAULT_URL;
        }
        return url.trim();
    }

    private void check() {
        if (this.busy) {
            return;
        }
        this.busy = true;
        try {
            String url = this.manifestUrl();
            HttpResponse<String> response = this.client.send(
                HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "HomebaseBotOrbitals/" + this.currentVersion())
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            if (response.statusCode() != 200) {
                this.plugin.getLogger().warning("Update check failed: " + url + " answered HTTP " + response.statusCode());
                return;
            }
            String body = response.body();
            String remote = match(VERSION_PATTERN, body);
            if (remote == null) {
                this.plugin.getLogger().warning("Update check failed: manifest has no version field.");
                return;
            }
            if (compareVersions(remote, this.currentVersion()) <= 0) {
                if (this.plugin.getConfig().getBoolean("updates.debug", false)) {
                    this.plugin.getLogger().info("HomebaseBotOrbitals is up to date (" + this.currentVersion() + ").");
                }
                return;
            }

            String notes = jsonField(body, "notes");
            this.plugin.getLogger().warning("HomebaseBotOrbitals " + remote + " is available (this is " + this.currentVersion() + ")." + (notes == null || notes.isEmpty() ? "" : " " + notes));
            if (!this.plugin.getConfig().getBoolean("updates.auto-download", true)) {
                return;
            }
            String download = match(DOWNLOAD_PATTERN, body);
            if (download == null || download.isEmpty()) {
                this.plugin.getLogger().warning("Update manifest has no download URL.");
                return;
            }
            String wantedSha = match(SHA_PATTERN, body);
            HttpResponse<byte[]> jar = this.client.send(
                HttpRequest.newBuilder(URI.create(download))
                    .timeout(Duration.ofSeconds(90))
                    .header("User-Agent", "HomebaseBotOrbitals/" + this.currentVersion())
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            if (jar.statusCode() != 200) {
                this.plugin.getLogger().warning("Update download failed: HTTP " + jar.statusCode());
                return;
            }
            byte[] bytes = jar.body();
            if (wantedSha != null) {
                String gotSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                if (!gotSha.equalsIgnoreCase(wantedSha)) {
                    this.plugin.getLogger().severe("Update download rejected: SHA-256 mismatch (expected " + wantedSha + ", got " + gotSha + ").");
                    return;
                }
            }

            File updateDir = new File(this.plugin.getDataFolder().getParentFile(), this.plugin.getServer().getUpdateFolder());
            if (!updateDir.isDirectory() && !updateDir.mkdirs()) {
                this.plugin.getLogger().warning("Couldn't create update folder " + updateDir);
                return;
            }
            Path target = new File(updateDir, this.ownJarName()).toPath();
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicFailed) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            this.plugin.getLogger().info("Downloaded HomebaseBotOrbitals " + remote + " to " + target + " - restarting to install it.");
            if (this.plugin.getConfig().getBoolean("updates.restart-after-download", true)) {
                long delay = Math.max(1L, this.plugin.getConfig().getLong("updates.restart-delay-seconds", 5L));
                this.plugin.getLogger().info("Restarting the server in " + delay + "s to update HomebaseBotOrbitals to " + remote + ".");
                Bukkit.getScheduler().runTaskLater(this.plugin, () -> {
                    this.plugin.getLogger().info("Restarting the server now to install HomebaseBotOrbitals " + remote + ".");
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "restart");
                }, delay * 20L);
            }
        } catch (Throwable failure) {
            this.plugin.getLogger().warning("Update check failed: " + failure);
        } finally {
            this.busy = false;
        }
    }

    private String currentVersion() {
        return this.plugin.getPluginMeta().getVersion();
    }

    private String ownJarName() {
        try {
            URL location = BotOrbitalsPlugin.class.getProtectionDomain().getCodeSource().getLocation();
            File file = new File(location.toURI());
            if (file.isFile() && file.getName().endsWith(".jar")) {
                return file.getName();
            }
        } catch (Throwable ignored) {
        }
        return "HomebaseBotOrbitals.jar";
    }

    private static String match(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String jsonField(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        if (!matcher.find()) {
            return null;
        }
        return matcher.group(1).replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\");
    }

    static int compareVersions(String a, String b) {
        String[] left = a.replaceFirst("^[vV]", "").split("[^0-9]+");
        String[] right = b.replaceFirst("^[vV]", "").split("[^0-9]+");
        int length = Math.max(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int x = i < left.length && !left[i].isEmpty() ? parseInt(left[i]) : 0;
            int y = i < right.length && !right[i].isEmpty() ? parseInt(right[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException failure) {
            return 0;
        }
    }
}
