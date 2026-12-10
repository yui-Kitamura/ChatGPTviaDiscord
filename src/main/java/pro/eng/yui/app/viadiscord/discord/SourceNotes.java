package pro.eng.yui.app.viadiscord.discord;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import pro.eng.yui.app.viadiscord.domain.model.CharacterReply;

/**
 * Only append citation URLs that are absent from the displayed answer.
 */
public final class SourceNotes {

    private static final Pattern HTTPS_URL = Pattern.compile("https://[^\\s<>\\\"'`()\\[\\]{}。、」』]+");

    public static List<String> publicLookupUrls(String text) {
        return HTTPS_URL.matcher(text).results()
            .map(match -> match.group().replaceFirst("[.,;!?]+$", ""))
            .map(SourceNotes::publicLookupUrl)
            .filter(url -> !url.isEmpty())
            .distinct()
            .limit(8)
            .toList();
    }

    private static String publicLookupUrl(String url) {
        try {
            var uri = URI.create(url);
            String host = uri.getHost();
            if( host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null ||
                (uri.getPort() != -1 && uri.getPort() != 443)) {
                return "";
            }
            host = host.toLowerCase(Locale.ROOT);
            if( !host.matches(".*\\.[a-z][a-z0-9-]*") ||
                host.matches(".*\\.(localhost|local|internal|lan|home|test|invalid|onion)") ||
                host.matches("(^|.*\\.)(discord\\.com|discordapp\\.com|discordapp\\.net|discord\\.gg)")) {
                return "";
            }
            return url.split("#", 2)[0];
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    static String format(List<String> sources, String body) {
        var missing = sources.stream().distinct().filter(
            url -> !Pattern.compile(Pattern.quote(url) + "(?=$|[\\s<>\"'`)\\]}。、」』]|[.,;!?](?=\\s|$))").matcher(
                body
            ).find()
        ).toList();
        return missing.isEmpty() ? "" : "出典:\n" + String.join("\n", missing);
    }

    public static String body(CharacterReply reply) {
        return reply.summary() +
            "\n" +
            String.join("\n", reply.posts().stream().map(CharacterReply.Post::text).toList());
    }
}
