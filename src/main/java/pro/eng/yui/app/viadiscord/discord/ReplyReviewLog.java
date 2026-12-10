package pro.eng.yui.app.viadiscord.discord;

import java.util.List;
import net.dv8tion.jda.api.entities.Guild;
import pro.eng.yui.app.viadiscord.support.FailureDiagnostics;

public final class ReplyReviewLog {

    private ReplyReviewLog() {}

    public static void regeneration(Guild guild, int retry, int maxRetries, String reason) {
        var channel = guild.getSystemChannel();
        if(channel == null) { return; }

        String text = "**#agents 適合検査: NO_GO（再生成 "+ retry +"/"+ maxRetries +"）**\n"+
            (reason.isEmpty() ? "検査理由の記載がありませんでした。" : reason);
        try {
            for(String chunk : DiscordText.split(text)) {
                channel.sendMessage(chunk)
                    .setAllowedMentions(List.of())
                    .queue(null, error -> FailureDiagnostics.log("REPLY_REVIEW_LOG", error, channel.getId()));
            }
        } catch (RuntimeException error) {
            FailureDiagnostics.log("REPLY_REVIEW_LOG", error, channel.getId());
        }
    }
}
