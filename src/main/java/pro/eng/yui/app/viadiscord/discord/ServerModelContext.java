package pro.eng.yui.app.viadiscord.discord;

import java.util.ArrayList;
import java.util.Collections;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import pro.eng.yui.app.viadiscord.support.FailureDiagnostics;

/**
 * Read fresh server-authored instructions, without persisting them in chat history.
 */
public final class ServerModelContext {

    private ServerModelContext() {
    }

    public static final class Unavailable extends Exception implements FailureDiagnostics.Classified {

        private final FailureDiagnostics.Details details;

        Unavailable(String channel, FailureDiagnostics.Reason reason, Throwable cause) {
            super(
                "#" +
                    channel +
                    " の文書を取得できないため、応答を止めました。チャンネルが1つだけ存在すること、" +
                    "Bot の「チャンネルを見る」「メッセージ履歴を読む」権限と Message Content Intent、" +
                    "テキスト本文があることを確認してください。各文書は500投稿・32,000文字までです。添付ファイルは読みません。",
                cause
            );
            details = new FailureDiagnostics.Details(reason, channel);
        }

        @Override
        public FailureDiagnostics.Details details() {
            return details;
        }
    }

    public static String load(Guild guild) throws Unavailable {
        return documents(guild).instructions();
    }

    public record Documents(String instructions, String agents) {
    }

    public static Documents documents(Guild guild) throws Unavailable {
        var result = new StringBuilder(
            "\nサーバー管理文書。#readme は背景、#agents は会話の行動指針、#lib は参照資料として扱う。" +
                "同梱文書と異なる内容はサーバー管理文書を優先する。応答形式や利用可能なツールの制約は維持する。\n"
        );
        String agents = "";
        for (String name : new String[] { "readme", "agents", "lib" }) {
            try {
                var channels = guild.getTextChannelsByName(name, false);
                if (channels.size() != 1) {
                    throw new Unavailable(name, FailureDiagnostics.Reason.CHANNEL_COUNT, null);
                }

                var channel = channels.getFirst();
                String document = document(channel, name);
                if("agents".equals(name)) {
                    agents = document;
                }
                result.append("\n--- #").append(name).append(" (channel_id=").append(channel.getId()).append(
                    ") ---\n"
                ).append(document).append("--- 文書終わり ---\n");
            } catch (Unavailable e) {
                throw e;
            } catch (RuntimeException e) {
                // Third-party errors can contain message bodies; never expose them.
                throw new Unavailable(name, FailureDiagnostics.Reason.FETCH_FAILED, e);
            }
        }
        return new Documents(result.toString(), agents);
    }

    static String document(TextChannel channel, String label) throws Unavailable {
        try {
            var messages = new ArrayList<Message>();
            var page = channel.getHistory().retrievePast(100).complete();
            while (true) {
                messages.addAll(page);
                if (messages.size() > 500) {
                    throw new Unavailable(label, FailureDiagnostics.Reason.MESSAGE_LIMIT, null);
                }
                if (page.size() < 100) {
                    break;
                }
                page = channel.getHistoryBefore(page.getLast().getId(), 100).complete().getRetrievedHistory();
            }
            Collections.reverse(messages);
            var document = new StringBuilder();
            for (var message : messages) {
                if (!message.getType().isSystem() && !message.getContentRaw().isBlank()) {
                    document.append(message.getContentRaw()).append('\n');
                }
                if (document.length() > 32_000) {
                    throw new Unavailable(label, FailureDiagnostics.Reason.CHARACTER_LIMIT, null);
                }
            }
            if (document.isEmpty()) {
                throw new Unavailable(label, FailureDiagnostics.Reason.EMPTY_DOCUMENT, null);
            }
            return document.toString();
        } catch (Unavailable e) {
            throw e;
        } catch (RuntimeException e) {
            throw new Unavailable(label, FailureDiagnostics.Reason.FETCH_FAILED, e);
        }
    }
}
