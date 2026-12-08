package pro.eng.yui.app.viadiscord.discord;

import java.util.*;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;

/**
 * Bounded source excerpts, kept separate from the immutable forwarded snapshot.
 */
public final class ForwardSourceContext {

    public static String revisit(Guild guild, Member requester, String channelId, List<String> messageIds) {
        if(messageIds.isEmpty()) { return ""; }

        try {
            if( !(guild.getGuildChannelById(channelId) instanceof GuildMessageChannel channel) ||
                !MessageNeighborhoodContext.canRead(channel, requester) ||
                !MessageNeighborhoodContext.canRead(channel, guild.getSelfMember())) {
                return "";
            }
            for(String id : messageIds) {
                Message message;
                try {
                    message = channel.retrieveMessageById(id).timeout(10, TimeUnit.SECONDS).complete();
                } catch(RuntimeException unavailable) {
                    continue;
                }
                if( message != null && id.equals(message.getId()) && channelId.equals(message.getChannelId()) &&
                    !message.getMessageSnapshots().isEmpty()) {
                    return revisit(guild, requester, message);
                }
            }
        } catch(RuntimeException unavailable) {
            return "";
        }
        return "";
    }

    public static String revisit(Guild guild, Member requester, Message forward) {
        if(forward == null) { return ""; }

        String context = load(guild, requester, List.of(forward));
        if(context.isEmpty()) { return ""; }

        return "\n\n履歴内で直近の転送（転送先の message_id=" + forward.getId() + "）の参照資料。" + context;
    }

    public static String load(Guild guild, Member requester, List<Message> messages) {
        var result = new StringBuilder();
        var seen = new HashSet<String>();
        for (var message : messages) {
            if (message.getMessageSnapshots().isEmpty()) {
                continue;
            }

            var ref = message.getMessageReference();
            if (ref == null) {
                continue;
            }
            String sourceGuild = ref.getGuildId();
            // Discord may omit guild_id on forwards. The neighborhood loader still
            // resolves the source channel exclusively through the current guild.
            if (sourceGuild != null && !"0".equals(sourceGuild) && !guild.getId().equals(sourceGuild)) {
                continue;
            }

            String source = ref.getChannelId() + "/" + ref.getMessageId();
            if (!seen.add(source)) {
                continue;
            }
            // A batch currently has at most one forward. Keep a bound if that changes.

            if (result.length() > 0) {
                break;
            }
            result.append(MessageNeighborhoodContext.load(
                guild, requester, ref.getChannelId(), ref.getMessageId(), "転送元", "元投稿"
            ));
        }
        return result.toString();
    }

}
