package dev.inlineconsole;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which web pages may send logs. Any site open in a browser can POST to 127.0.0.1, so only pages on local
 * hosts are let in, plus the hosts a dev server says its app is opened from (Next.js allowedDevOrigins).
 */
final class Origins {
    // not java.net.URI: it finds no host in names with an underscore, which browsers accept
    private static final Pattern ORIGIN = Pattern.compile("[a-z][a-z0-9+.-]*://(\\[[0-9a-f:.]+]|[\\w.-]+)(?::\\d+)?");
    // names that never belong to a public site, and loopback / private network addresses
    private static final Pattern LOCAL = Pattern.compile("(?:.+\\.)?localhost|.+\\.(?:test|local)|\\[(?:::1|f[cd][0-9a-f]{2}:.*|fe80:.*)]");
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(?:\\.\\d{1,3}){3}");
    private static final Pattern PRIVATE = Pattern.compile("(?:127|10|192\\.168|169\\.254|172\\.(?:1[6-9]|2\\d|3[01]))\\..+");

    private Origins() {}

    /** own: hosts such as "dev.example.com", or "*.example.com" (one level below) and "**.example.com" (any), as in Next.js. */
    static boolean allowed(String origin, Collection<String> own) {
        Matcher parts = ORIGIN.matcher(origin.toLowerCase(Locale.ROOT));
        if (!parts.matches()) return false; // also "null": a sandboxed frame or a local file
        String name = parts.group(1);
        if (LOCAL.matcher(name).matches()) return true;
        if (IPV4.matcher(name).matches() && PRIVATE.matcher(name).matches()) return true;
        for (String entry : own) {
            String pattern = entry.toLowerCase(Locale.ROOT);
            if (name.equals(pattern)) return true;
            if (pattern.startsWith("**.") && name.endsWith(pattern.substring(2))) return true;
            if (pattern.startsWith("*.") && name.indexOf('.') > 0 && name.substring(name.indexOf('.')).equals(pattern.substring(1))) return true;
        }
        return false;
    }

    static void selfCheck() {
        for (String ok : List.of("http://localhost:3000", "https://localhost", "http://app.localhost:3000", "http://127.0.0.1:5173",
                "http://[::1]:3000", "http://192.168.1.20:3000", "http://172.20.0.1", "http://shop.test", "http://my-mac.local:3000",
                "http://my_app.localhost:3000", "http://[fd00::5]:3000")) {
            AutoConnect.check(allowed(ok, List.of()), "takes logs from " + ok);
        }
        for (String bad : List.of("null", "", "https://example.com", "https://localhost.example.com", "https://10.example.com",
                "https://127.0.0.1.example.com", "http://8.8.8.8", "http://172.32.0.1", "https://notlocalhost", "https://a b",
                "http://[2001:db8::1]", "https://localhost@example.com", "https://example.com/.localhost")) {
            AutoConnect.check(!allowed(bad, List.of("", "*")), "refuses logs from " + bad);
        }
        List<String> own = List.of("dev.example.com", "*.corp.example", "**.deep.example");
        AutoConnect.check(allowed("https://dev.example.com:3000", own) && allowed("https://a.corp.example", own)
                && allowed("https://a.b.deep.example", own), "takes the app's own hosts");
        AutoConnect.check(!allowed("https://x.dev.example.com", own) && !allowed("https://evilcorp.example", own)
                && !allowed("https://a.b.corp.example", own), "only those hosts");
    }
}
