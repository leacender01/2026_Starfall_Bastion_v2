package com.starfall.bastion.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Lightweight async GitHub Releases version checker for leacender01/2026_Starfall_Bastion_v2.
 * Config balance hot-reloading is handled by /starfall reload; full updates use Prism/Updater/deploy scripts.
 */
public final class StarfallUpdateChecker {
    private static final String DEFAULT_REPO = "leacender01/2026_Starfall_Bastion_v2";
    private static final String DEFAULT_VERSION = "0.4.0";
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private StarfallUpdateChecker() {}

    public record BuildMeta(String version, String githubRepo) {}

    public record CheckResult(boolean ok, String localVersion, String latestTag, boolean updateAvailable, String message) {}

    public static BuildMeta readBuildMeta(Path gameDir) {
        if (gameDir == null) return new BuildMeta(DEFAULT_VERSION, DEFAULT_REPO);
        Path metaPath = gameDir.resolve("config").resolve("starfall_build_meta.json");
        try {
            if (Files.isRegularFile(metaPath)) {
                String raw = Files.readString(metaPath, StandardCharsets.UTF_8);
                JsonElement el = JsonParser.parseString(raw);
                if (el != null && el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    String ver = o.has("version") ? o.get("version").getAsString() : DEFAULT_VERSION;
                    String repo = o.has("github_repo") ? o.get("github_repo").getAsString() : DEFAULT_REPO;
                    return new BuildMeta(ver, repo);
                }
            }
        } catch (Throwable ignored) {
        }
        return new BuildMeta(DEFAULT_VERSION, DEFAULT_REPO);
    }

    public static boolean checkAsync(MinecraftServer server, Consumer<CheckResult> onComplete) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            return false;
        }
        Path gameDir = server.getServerDirectory();
        BuildMeta meta = readBuildMeta(gameDir);
        String apiUrl = "https://api.github.com/repos/" + meta.githubRepo() + "/releases/latest";

        CompletableFuture.runAsync(() -> {
            CheckResult res;
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(apiUrl))
                        .timeout(Duration.ofSeconds(8))
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "StarfallBastionV2/0.4.0")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 404) {
                    res = new CheckResult(true, meta.version(), "", false,
                            "目前版本 v" + meta.version() + "（遠端儲存庫尚無已發佈 Release）。");
                } else if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    res = new CheckResult(false, meta.version(), "", false,
                            "版本檢查失敗（HTTP " + resp.statusCode() + "），目前版本 v" + meta.version() + "。");
                } else {
                    JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                    String tag = obj.has("tag_name") ? obj.get("tag_name").getAsString() : "";
                    String normLatest = normalizeSemverCore(tag);
                    String normLocal = normalizeSemverCore(meta.version());
                    boolean avail = !normLatest.isBlank() && !normLatest.equalsIgnoreCase(normLocal);
                    String msg = avail
                            ? "發現新版本 " + tag + "（目前 v" + meta.version() + "），請透過 Prism 或 Updater 更新！"
                            : "目前已是最新版本 v" + meta.version() + "。";
                    res = new CheckResult(true, meta.version(), tag, avail, msg);
                }
            } catch (Exception ex) {
                res = new CheckResult(false, meta.version(), "", false,
                        "離線或無法連線至 GitHub Releases，目前本地版本 v" + meta.version() + "。");
            } finally {
                IN_FLIGHT.set(false);
            }
            final CheckResult finalRes = res;
            server.execute(() -> {
                if (onComplete != null) onComplete.accept(finalRes);
            });
        });
        return true;
    }

    public static String normalizeSemverCore(String rawTagOrVersion) {
        if (rawTagOrVersion == null) return "";
        String s = rawTagOrVersion.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1);
        }
        int dash = s.indexOf('-');
        if (dash > 0) {
            s = s.substring(0, dash);
        }
        return s.trim();
    }

    public static void checkOnStartup(MinecraftServer server) {
        checkAsync(server, res -> {
            if (res.updateAvailable()) {
                for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                    sp.sendSystemMessage(Component.literal("§e[版本提示] §f" + res.message()));
                }
            }
        });
    }
}
