import java.net.IDN;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import kotlin.coroutines.Continuation;
import kotlin.jvm.functions.Function1;
import okhttp3.*;
import org.koitharu.kotatsu.parsers.*;
import org.koitharu.kotatsu.parsers.bitmap.Bitmap;
import org.koitharu.kotatsu.parsers.config.*;
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl;
import org.koitharu.kotatsu.parsers.model.MangaSource;

/** Runs on the build JVM with the same parser artifact as the app. No site requests. */
class LinkInventory extends MangaLoaderContext {
    private final OkHttpClient client = new OkHttpClient();
    public OkHttpClient getHttpClient() { return client; }
    public CookieJar getCookieJar() { return client.cookieJar(); }
    public ParsersBundle getParsers() { return ParsersBundleImpl.INSTANCE; }
    public String getDefaultUserAgent() { return "Futon"; }
    public MangaSourceConfig getConfig(MangaSource source) {
        return new MangaSourceConfig() {
            public <T> T get(ConfigKey<T> key) { return key.getDefaultValue(); }
        };
    }
    public Object evaluateJs(String js, Continuation<? super String> c) { throw new UnsupportedOperationException(); }
    public Object evaluateJs(String url, String js, long timeout, Continuation<? super String> c) {
        throw new UnsupportedOperationException();
    }
    public Response redrawImageResponse(Response r, Function1<? super Bitmap, ? extends Bitmap> f) {
        throw new UnsupportedOperationException();
    }
    public Bitmap createBitmap(int w, int h) { throw new UnsupportedOperationException(); }

    // This list should be minimized to VERY common, well behaved, long lived sources.
    // The user must MANUALLY enable each source by hand due to an android limitation,
    // large numbers of sources in this list will make it tedius for the end user.
    private static final Map<String, Set<String>> BROWSER_HOSTS = Map.of(
        "MangaDex", Set.of("mangadex.org", "www.mangadex.org"),
        "Webtoons", Set.of("webtoons.com", "www.webtoons.com", "m.webtoons.com")
    );

    // URL parsing also applies to links received through Share, independent of browser registration.
    private static String pathRules(String source) {
        if (source.equals("MANGADEX")) return "MangaDex";
        if (source.startsWith("WEBTOONS_") || source.startsWith("LINEWEBTOONS_")) return "Webtoons";
        if (source.equals("COMICK_FUN")) return "ComicK";
        return "";
    }

    public static void main(String[] args) throws Exception {
        var context = new LinkInventory();
        var inventory = new TreeSet<String>();
        var webtoonsLanguages = new TreeSet<String>();
        var groups = new TreeMap<String, Set<String>>();
        for (var source : context.getParsers().getSources()) {
            if (source.isBroken()) continue;
            String name = source.getName();
            String group = pathRules(name);
            if (group.equals("Webtoons")) {
                String locale = source.getLocale();
                webtoonsLanguages.add(switch (locale) {
                    case "zh" -> "zh-hant";
                    case "in" -> "id";
                    default -> locale;
                });
            }
            var parser = context.newParserInstance(source);
            for (String domain : parser.getConfigKeyDomain().presetValues) {
                String host = IDN.toASCII(domain.trim()).toLowerCase(Locale.ROOT);
                if (!host.matches("[a-z0-9-]+(\\.[a-z0-9-]+)+")) continue;
                var hosts = new TreeSet<String>();
                hosts.add(host);
                if (host.equals("mangadex.org") || host.equals("webtoons.com")) hosts.add("www." + host);
                if (host.equals("webtoons.com")) hosts.add("m." + host);
                for (String address : hosts) {
                    boolean browser = BROWSER_HOSTS.getOrDefault(group, Set.of()).contains(address);
                    if (browser) groups.computeIfAbsent(group, k -> new TreeSet<>()).add(address);
                    inventory.add(address + "\t" + name + "\t" + group + "\t" + (browser ? group : ""));
                }
            }
        }
        Path assets = Files.createDirectories(Path.of(args[0]));
        Files.write(assets.resolve("link-domains.tsv"), inventory);
        String base = "io.github.landwarderer.futon.links.";
        var xml = new StringBuilder("""
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application>
                <activity android:name="io.github.landwarderer.futon.links.LinkActivity" android:exported="false"/>
            """);
        for (var entry : groups.entrySet()) {
            String group = entry.getKey();
            xml.append("""
                <activity-alias android:name="%s" android:targetActivity="%s" android:enabled="false" android:exported="true">
                  <intent-filter android:autoVerify="false">
                    <action android:name="android.intent.action.VIEW"/>
                    <category android:name="android.intent.category.DEFAULT"/>
                    <category android:name="android.intent.category.BROWSABLE"/>
                    <data android:scheme="https"/>
                    <data android:scheme="http"/>
                """.formatted(base + group, base + "LinkActivity"));
            for (String host : entry.getValue()) xml.append("    <data android:host=\"" + host + "\"/>\n");
            if (group.equals("MangaDex")) {
                xml.append("    <data android:pathPrefix=\"/title/\"/>\n    <data android:pathPrefix=\"/chapter/\"/>\n");
            }
            if (group.equals("Webtoons")) {
                // Android simple globs stop at the next slash. Viewer URLs may include an episode slug.
                for (String language : webtoonsLanguages) {
                    for (String path : List.of("/.*/.*/list", "/.*/.*/viewer", "/.*/.*/.*/viewer")) {
                        for (String suffix : List.of("", "/")) {
                            xml.append("    <data android:pathPattern=\"/").append(language)
                                .append(path).append(suffix).append("\"/>\n");
                        }
                    }
                }
            }
            xml.append("  </intent-filter>\n</activity-alias>\n");
        }
        xml.append("</application></manifest>\n");
        Path manifest = Path.of(args[1]);
        Files.createDirectories(manifest.getParent());
        Files.writeString(manifest, xml);
        System.out.println("Parser " + context.getParsers().getRevision() + ", " + inventory.size() + " host/source pairs, "
            + groups.values().stream().mapToInt(Set::size).sum() + " browser hosts");
    }
}
