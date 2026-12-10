package pro.eng.yui.app.viadiscord.core;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.eng.yui.app.viadiscord.data.local.ChatGptAccounts;
import pro.eng.yui.app.viadiscord.data.local.ChatHistory;
import pro.eng.yui.app.viadiscord.data.local.ResponseSettings;
import pro.eng.yui.app.viadiscord.data.remote.ChatGptException;
import pro.eng.yui.app.viadiscord.data.remote.ChatGptSession;
import pro.eng.yui.app.viadiscord.data.remote.OpenAiTransport;
import pro.eng.yui.app.viadiscord.data.remote.OpenAiTransport.ReplyReview;
import pro.eng.yui.app.viadiscord.data.remote.OpenAiTransport.ReplyVerdict;
import pro.eng.yui.app.viadiscord.discord.AiAccess;
import pro.eng.yui.app.viadiscord.discord.AiAccessTest;
import pro.eng.yui.app.viadiscord.discord.AttachmentHttpFixture;
import pro.eng.yui.app.viadiscord.discord.AttachmentInputTest;
import pro.eng.yui.app.viadiscord.discord.ChannelControlsTest;
import pro.eng.yui.app.viadiscord.discord.ChannelHistoryContextTest;
import pro.eng.yui.app.viadiscord.discord.CharacterRoles;
import pro.eng.yui.app.viadiscord.discord.ForwardSourceContextTest;
import pro.eng.yui.app.viadiscord.discord.GvdListener;
import pro.eng.yui.app.viadiscord.discord.GvdListenerTest;
import pro.eng.yui.app.viadiscord.discord.MessageInputTest;
import pro.eng.yui.app.viadiscord.discord.ServerModelContextTest;
import pro.eng.yui.app.viadiscord.discord.SpeakerAboutContextTest;
import pro.eng.yui.app.viadiscord.discord.VisitorAccessTest;
import pro.eng.yui.app.viadiscord.discord.VisitorHistoryContextTest;
import pro.eng.yui.app.viadiscord.domain.model.CharacterReplyTest;
import pro.eng.yui.app.viadiscord.domain.model.CharacterSpec;
import pro.eng.yui.app.viadiscord.domain.model.ResponseMode;
import pro.eng.yui.app.viadiscord.support.ChatTimestamps;
import pro.eng.yui.app.viadiscord.support.FailureDiagnosticsTest;

@org.junit.jupiter.api.extension.ExtendWith(AttachmentHttpFixture.class)
class AiConversationTest {

    @TempDir
    Path directory;
    static final String ROLE = "1565364891676713192", USER = "123456789012345678";
    private static final String OTHER_CHANNEL = "456789012345678901";

    @Test
    void visitorChannelRebuildsProviderHistoryWithoutPersistingContextOrReusingOldIdentity() throws Exception {
        var captured = new AtomicReference<List<Map<String, Object>>>();
        var transport = approvingTransport();
        when(transport.respond(anyString(), anyString(), anyString(), anyList(), any(OpenAiTransport.Progress.class)))
                .thenAnswer(i -> {
                    captured.set(List.copyOf(i.getArgument(3)));
                    return "answer";
                });
        var h = event(USER, true, "3", "今回の依頼");
        var sentMessage = h.reply.complete();
        doAnswer(i -> {
            i.<java.util.function.Consumer<Message>>getArgument(0).accept(sentMessage);
            return null;
        }).when(h.reply).queue(any(), any());
        var plain = ChannelHistoryContextTest.post("1", "間のメンションなし発言", false);
        var forwarded = ChannelHistoryContextTest.post("2", "", false);
        var source = new ForwardSourceContextTest();
        source.source(ForwardSourceContextTest.post(100, "転送元の投稿"), List.of(), List.of());
        String guildId = h.guild.getId();
        var snapshot = MessageInputTest.snapshot("転送コピー");
        when(source.ref.getGuildId()).thenReturn(guildId);
        when(forwarded.getMessageSnapshots()).thenReturn(List.of(snapshot));
        when(forwarded.getMessageReference()).thenReturn(source.ref);
        var requester = h.messageEvent.getMember();
        VisitorHistoryContextTest.history(h.guild, requester, ChannelControlsTest.CHANNEL, "3", forwarded, plain);
        when(h.guild.getGuildChannelById("channel")).thenReturn(source.channel);
        when(source.bot.hasPermission(
            h.guild.getGuildChannelById(ChannelControlsTest.CHANNEL),
            net.dv8tion.jda.api.Permission.VIEW_CHANNEL, net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
        )).thenReturn(true);
        when(h.guild.getSelfMember()).thenReturn(source.bot);
        when(requester.hasPermission(
            source.channel, net.dv8tion.jda.api.Permission.VIEW_CHANNEL, net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
        )).thenReturn(true);
        var history = new ChatHistory(directory.resolve("history"));
        String key = ChannelControlsTest.CHANNEL + "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var saved = history.load(key);
        saved.turns.add(Map.of("role", "user", "content", "obsolete-role-snapshot"));
        saved.turns.add(Map.of("role", "assistant", "content", "obsolete-answer"));
        history.save(key, saved);
        var access = new AiAccess(directory, ROLE);
        access.visitors.setChannel(ChannelControlsTest.CHANNEL);
        access.visitors.setChannel(OTHER_CHANNEL);
        try(var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try(var ai = new AiConversation(
                access, h.controls, session, transport,
                new ResponseSettings(directory.resolve("mode.properties")), history, "guide"
            )) {
                var done = new CountDownLatch(1);
                ai.onResponseCompleted(done::countDown);
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, captured.get().size());
        String sent = ChatGptAccounts.JSON.writeValueAsString(captured.get());
        assertTrue(sent.contains("間のメンションなし発言"));
        assertTrue(sent.contains("今回の依頼"));
        assertTrue(sent.contains("転送コピー"));
        assertTrue(sent.contains("転送元の投稿"));
        assertFalse(sent.contains("obsolete-role-snapshot"));
        assertFalse(sent.contains("obsolete-answer"));
        verify(transport).reviewReply(anyString(), anyString(), anyString(), argThat(
            turns -> turns.size() == 3 && turns.getFirst().equals(captured.get().getFirst())
        ));
        String persisted = ChatGptAccounts.JSON.writeValueAsString(history.load(key));
        assertFalse(persisted.contains("間のメンションなし発言"));
        assertFalse(persisted.contains("転送元の投稿"));
    }

    @Test
    void unmentionedVisitorSpeechDoesNotStartGenerationOrFetchHistory() throws Exception {
        var h = event(USER, false, "1", "普通の発言");
        var member = VisitorAccessTest.visitor();
        when(h.messageEvent.getMember()).thenReturn(member);
        var access = new AiAccess(directory, ROLE);
        access.visitors.setChannel(ChannelControlsTest.CHANNEL);
        var transport = mock(OpenAiTransport.class);
        try(var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0);
            var ai = new AiConversation(
                access, h.controls, session, transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                new ChatHistory(directory.resolve("history")), "guide"
            )) {
            new GvdListener(h.controls, ai).onMessageReceived(h.messageEvent);
        }
        verifyNoInteractions(transport);
        verify(h.guild, never()).getGuildChannelById(anyString());
    }

    private static OpenAiTransport approvingTransport() throws Exception {
        var transport = mock(OpenAiTransport.class);
        when(transport.reviewReply(anyString(), anyString(), anyString(), anyList()))
            .thenReturn(new ReplyReview(ReplyVerdict.GO, ""));
        return transport;
    }

    private static class ApprovingTransport extends OpenAiTransport {

        ApprovingTransport() {
            super(Duration.ofSeconds(3));
        }

        @Override
        public String readPublicSources(String token, String model, List<String> urls) {
            return "";
        }

        @Override
        public ReplyReview reviewReply(String token, String model, String instructions, List<Map<String, Object>> input) {
            return new ReplyReview(ReplyVerdict.GO, "");
        }
    }

    @Test
    void deleteDuringGenerationDiscardsResponseAndNeverRestoresHistory() throws Exception {
        var transport = approvingTransport();
        var active = new AtomicReference<AiConversation>();
        var called = new CountDownLatch(1);
        when(transport.respond(anyString(), anyString(), anyString(), anyList(), any(OpenAiTransport.Progress.class)))
                .thenAnswer(i -> {
                    active.get().deleted(ChannelControlsTest.CHANNEL, List.of("deleted"));
                    called.countDown();
                    return "answer quoting deleted input";
                });
        var h = event(USER, true, "deleted", "private input");
        var history = new ChatHistory(directory.resolve("history"));
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE), h.controls, session, transport,
                new ResponseSettings(directory.resolve("mode.properties")), history, "guide"
            )) {
                active.set(ai);
                ai.accept(h.messageEvent);
                assertTrue(called.await(5, TimeUnit.SECONDS));
                ai.switchMode(h.guild, h.messageEvent.getChannel(), ResponseMode.QA).get(5, TimeUnit.SECONDS);
            }
        }
        verify(h.message, never()).reply(anyString());
        String key = ChannelControlsTest.CHANNEL + "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(history.load(key).turns.isEmpty());
    }

    @Test
    void deletedPendingRequestIsNotSentToProvider() throws Exception {
        var transport = approvingTransport();
        var h = event(USER, true, "pending", "private input");
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE), h.controls, session, transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                new ChatHistory(directory.resolve("history")), "guide"
            )) {
                ai.accept(h.messageEvent);
                ai.deleted(ChannelControlsTest.CHANNEL, List.of("pending"));
                ai.switchMode(h.guild, h.messageEvent.getChannel(), ResponseMode.QA).get(5, TimeUnit.SECONDS);
            }
        }
        verify(transport, never()).respond(anyString(), anyString(), anyString(), anyList(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "THREAD, before-send", "THREAD, other-post", "THREAD, reply-target",
        "QA, before-send", "QA, other-post", "QA, reply-target"
    })
    void deliveryAppliesDeletionAtTheFirstSendBoundary(ResponseMode mode, String scenario) throws Exception {
        boolean thread = mode == ResponseMode.THREAD;
        boolean beforeSend = "before-send".equals(scenario);
        boolean continues = "other-post".equals(scenario);
        boolean targetDeleted = "reply-target".equals(scenario);
        String channelId = ChannelControlsTest.CHANNEL;
        var h = event(USER, true, "request", "question");
        var channel = h.messageEvent.getChannel();
        when(h.message.getGuild()).thenReturn(h.guild);
        when(h.message.getChannel()).thenReturn(channel);
        var transport = approvingTransport();
        when(transport.respond(anyString(), anyString(), anyString(), anyList(), any(OpenAiTransport.Progress.class)))
                .thenReturn(thread ? CharacterReplyTest.REPLY.replace("[4]", "[]") : "答".repeat(2500));
        var history = new ChatHistory(directory.resolve("history"));
        String key = channelId + "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var previous = history.load(key);
        previous.turns.add(ChatTimestamps.turn("user", "old input", OffsetDateTime.now()));
        previous.turns.add(ChatTimestamps.turn("assistant", "old answer", OffsetDateTime.now()));
        previous.messageTurns.put("older-post", 0);
        history.save(key, previous);
        var settings = new ResponseSettings(directory.resolve("response.properties"));
        settings.setMode(channelId, mode);
        var gateway = new CharacterRoles.RoleGateway() {

            public boolean exists(String id) {
                return true;
            }

            public String create(String name) {
                return "456789012345678901";
            }
        };
        var summary = mock(Message.class);
        when(summary.getId()).thenReturn("summary");
        var postAction = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        var post = mock(Message.class);
        when(post.getId()).thenReturn("post");
        when(postAction.complete()).thenReturn(post);
        when(channel.sendMessage(anyString())).thenReturn(postAction);
        var completed = new AtomicInteger();
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE), h.controls, session, transport, settings, history, "guide",
                guild -> gateway
            )) {
                ai.onResponseCompleted(completed::incrementAndGet);
                if (beforeSend) {
                    when(h.message.reply(anyString())).thenAnswer(i -> {
                        ai.deleted(channelId, List.of("older-post"));
                        return h.reply;
                    });
                } else if (thread) {
                    when(h.reply.complete()).thenAnswer(i -> {
                        ai.deleted(channelId, List.of(targetDeleted ? "request" : "older-post"));
                        return summary;
                    });
                } else {
                    var chunks = new AtomicInteger();
                    doAnswer(i -> {
                        if (chunks.getAndIncrement() == 0) {
                            ai.deleted(channelId, List.of(targetDeleted ? "request" : "older-post"));
                        }
                        i.<java.util.function.Consumer<Message>>getArgument(0).accept(summary);
                        return null;
                    }).when(h.reply).queue(any(), any());
                }
                ai.accept(h.messageEvent);
                ai.switchMode(h.guild, channel, ResponseMode.QA).get(5, TimeUnit.SECONDS);
            }
        }

        if (thread) {
            verify(h.reply, times(beforeSend ? 0 : 1)).complete();
            verify(postAction, times(continues ? 1 : 0)).complete();
        } else {
            verify(h.reply, times(continues ? 2 : beforeSend ? 0 : 1)).queue(any(), any());
        }
        assertEquals(continues ? 1 : 0, completed.get());
        var saved = history.load(key);
        assertEquals(targetDeleted ? 2 : 0, saved.turns.size());
        assertNull(history.replyBody(key, "summary"));
        assertNull(history.replyBody(key, "post"));
        if (thread && continues) {
            assertEquals(Map.of(1L, "summary", 2L, "post"), saved.postMessages);
            assertEquals(3, saved.nextPost);
        }
    }

    GvdListenerTest event(String user, boolean allowed, String id, String content) throws Exception {
        var h = new GvdListenerTest();
        h.directory = directory;
        h.setUp();
        when(h.user.getId()).thenReturn(user);
        var member = AiAccessTest.member(false, allowed ? new String[] { ROLE } : new String[] {});
        when(h.messageEvent.getMember()).thenReturn(member);
        when(h.guild.getMemberById(user)).thenReturn(member);
        when(h.message.getTimeCreated()).thenReturn(OffsetDateTime.parse("2026-10-30T18:02:03Z"));
        when(h.message.getId()).thenReturn(id);
        when(h.message.getContentRaw()).thenReturn(content);
        var mentions = mock(net.dv8tion.jda.api.entities.Mentions.class);
        when(mentions.getRoles()).thenReturn(List.of());
        when(h.message.getMentions()).thenReturn(mentions);
        when(h.message.reply(anyString())).thenReturn(h.reply);
        var summary = mock(Message.class);
        when(summary.getId()).thenReturn("876654321098765432");
        when(h.reply.complete()).thenReturn(summary);
        ServerModelContextTest.documents(h.guild);
        return h;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "QA, NO_GO, 4, 4, NO_GO",
        "THREAD, NO_GO, 4, 4, NO_GO",
        "QA, INVALID, 1, 1, FAIL",
        "THREAD, INVALID, 1, 1, FAIL",
        "QA, review-error, 2, 2, FAIL",
        "THREAD, review-error, 2, 2, FAIL",
        "QA, regeneration-error, 2, 1, FAIL",
        "THREAD, regeneration-error, 2, 1, FAIL"
    })
    void sendsLatestDraftWithReviewStatus(
        ResponseMode mode,
        String scenario,
        int attempts,
        int reviews,
        String status
    ) throws Exception {
        var transport = mock(OpenAiTransport.class);
        boolean thread = mode == ResponseMode.THREAD;
        var generations = new AtomicInteger();
        when(transport.respond(anyString(), anyString(), anyString(), anyList(), any(OpenAiTransport.Progress.class)))
            .thenAnswer(i -> {
                int number = generations.incrementAndGet();
                if(number == 2 && scenario.equals("regeneration-error")) {
                    throw new java.io.IOException("generation failed");
                }
                String text = "返信案 " + number;
                return thread ? CharacterReplyTest.REPLY.replace("[4]", "[]").replace("説明します。", text) : text;
            });
        var checks = new AtomicInteger();
        when(transport.reviewReply(anyString(), anyString(), anyString(), anyList())).thenAnswer(i -> {
            int number = checks.incrementAndGet();
            if(number == 2 && scenario.equals("review-error")) {
                throw new java.io.IOException("review failed");
            }
            return scenario.equals("INVALID")
                ? new ReplyReview(ReplyVerdict.INVALID, "")
                : new ReplyReview(ReplyVerdict.NO_GO, "理由 " + number);
        });
        var h = event(USER, true, "reviewed", "incoming question");
        var channel = h.messageEvent.getChannel();
        var logChannel = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var logAction = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        when(h.guild.getSystemChannel()).thenReturn(logChannel);
        when(logChannel.sendMessage(anyString())).thenReturn(logAction);
        when(h.message.getChannel()).thenReturn(channel);
        var sent = mock(Message.class);
        when(sent.getId()).thenReturn("sent");
        var note = mock(Message.class);
        when(note.getId()).thenReturn("note");
        var postAction = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        when(channel.sendMessage(anyString())).thenReturn(postAction);
        when(postAction.complete()).thenReturn(sent, note);
        doAnswer(i -> {
            i.<java.util.function.Consumer<Message>>getArgument(0).accept(sent);
            return null;
        }).when(h.reply).queue(any(), any());

        var settings = new ResponseSettings(directory.resolve("mode.properties"));
        settings.setMode(ChannelControlsTest.CHANNEL, mode);
        String characterId = "556789012345678901";
        settings.putCharacter(new CharacterSpec("進行役", "気軽な雑談を回す"), characterId);
        var mentionedCharacter = mock(net.dv8tion.jda.api.entities.Role.class);
        when(mentionedCharacter.getId()).thenReturn(characterId);
        when(h.message.getMentions().getRoles()).thenReturn(List.of(mentionedCharacter));
        var gateway = mock(CharacterRoles.RoleGateway.class);
        when(gateway.create("GvD: 案内人")).thenReturn("456789012345678901");
        var history = new ChatHistory(directory.resolve("history"));
        try(var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try(var ai = new AiConversation(
                new AiAccess(directory, ROLE), h.controls, session, transport, settings, history, "guide",
                guild -> gateway
            )) {
                ai.accept(h.messageEvent);
                ai.switchMode(h.guild, channel, ResponseMode.QA).get(5, TimeUnit.SECONDS);
            }
        }
        var inputCaptor = org.mockito.ArgumentCaptor.<List<Map<String, Object>>>captor();
        var promptCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(transport, times(attempts)).respond(
            anyString(), anyString(), promptCaptor.capture(), inputCaptor.capture(), any(OpenAiTransport.Progress.class)
        );
        var generationInputs = inputCaptor.getAllValues();
        var initialInput = generationInputs.getFirst();
        for(int i=1; i<generationInputs.size(); i++) {
            var retryInput = generationInputs.get(i);
            assertEquals(initialInput, retryInput.subList(0, retryInput.size() - 1));
            assertEquals(Map.of("role", "user", "content", "検査メモ（NO_GO の理由）\n理由 " + i), retryInput.getLast());
        }
        var logOrder = inOrder(logChannel, logAction, transport);
        logOrder.verify(transport).respond(
            anyString(), anyString(), anyString(), eq(initialInput), any(OpenAiTransport.Progress.class)
        );
        for(int retry=1; retry<attempts; retry++) {
            logOrder.verify(logChannel).sendMessage(
                "**#agents 適合検査: NO_GO（再生成 " + retry + "/3）**\n理由 " + retry
            );
            logOrder.verify(logAction).setAllowedMentions(List.of());
            logOrder.verify(logAction).queue(isNull(), any());
            logOrder.verify(transport).respond(
                anyString(), anyString(), anyString(), eq(generationInputs.get(retry)), any(OpenAiTransport.Progress.class)
            );
        }
        verifyNoMoreInteractions(logChannel, logAction);
        String generationContext = promptCaptor.getAllValues().getFirst();
        assertTrue(generationContext.contains("server guidance"));
        assertTrue(generationContext.contains("server background"));
        assertTrue(generationContext.contains("気軽な雑談を回す"));
        assertTrue(generationContext.contains("今回メンションされたキャラ名: [\"進行役\"]"));
        assertEquals(thread, generationContext.contains("今回の先頭レス番号: 2"));
        assertTrue(generationContext.contains(thread ? "気軽な雑談の場" : "qaモード。"));
        verify(transport, times(reviews)).reviewReply(
            anyString(),
            anyString(),
            argThat(guide -> guide.contains("その会話へ適用できる具体的な長さの制約") &&
                guide.contains("投稿数やキャラ同士の掛け合いだけで冗長とみなさず") && guide.contains("具体的な理由")),
            argThat(turns -> turns.subList(0, turns.size() - 2).equals(initialInput) &&
                turns.get(turns.size() - 2).equals(Map.of(
                    "role", "user", "content", "返信案の生成時に Bot が渡した前提\n" + generationContext
                )) &&
                turns.getLast().get("content").toString().contains("返信案"))
        );
        String latestDraft = "返信案 " + reviews;
        String statusNote = "#agents 適合検査: " + status;
        if(thread) {
            verify(h.reply).complete();
            var delivery = inOrder(channel);
            delivery.verify(channel).sendMessage(endsWith(latestDraft));
            delivery.verify(channel).sendMessage(contains(statusNote));
            verify(postAction, times(2)).complete();
        } else {
            verify(h.message).reply(argThat((CharSequence body) ->
                body.toString().startsWith(latestDraft + "\n\n") && body.toString().contains(statusNote)
            ));
            verify(h.reply).queue(any(), any());
        }
        String key = ChannelControlsTest.CHANNEL + "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var saved = history.load(key);
        assertEquals(2, saved.turns.size());
        assertTrue(saved.turns.getLast().get("content").toString().contains(latestDraft));
        assertFalse(saved.turns.toString().contains("検査メモ"));
        assertEquals(thread ? 3 : 1, saved.nextPost);
    }

    @Test
    void onlyTheRegeneratedAndApprovedReplyIsSentAndSaved() throws Exception {
        var transport = approvingTransport();
        var generations = new AtomicInteger();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenAnswer(call -> {
            call.<OpenAiTransport.Progress>getArgument(4).sources(List.of("https://example.com/model-source"));
            return generations.incrementAndGet() == 1 ? "discarded draft" : "answer";
        });
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            String mentioned = "323456789012345678", guestRole = "423456789012345678";
            var h = event(USER, true, "new", "これについて <@" + mentioned + ">\nhttps://example.com/user-source");
            var urls = List.of("https://example.com/model-source", "https://example.com/user-source");
            when(transport.readPublicSources(anyString(), anyString(), eq(urls))).thenReturn("official source evidence");
            when(transport.reviewReply(anyString(), anyString(), anyString(), anyList())).thenAnswer(i -> {
                verify(h.message, never()).reply(anyString());
                var turns = i.<List<Map<String, Object>>>getArgument(3);
                assertTrue(turns.get(turns.size() - 3).get("content").toString().contains("official source evidence"));
                assertTrue(turns.get(turns.size() - 2).get("content").toString().contains("bound owner biography"));
                var candidate = turns.getLast().get("content").toString();
                return new ReplyReview(candidate.contains("\nanswer\n") ? ReplyVerdict.GO : ReplyVerdict.NO_GO, "");
            });
            when(h.messageEvent.getChannel().getName()).thenReturn("相談");
            var guest = AiAccessTest.member(false, guestRole);
            when(h.guild.getMemberById(mentioned)).thenReturn(guest);
            when(h.message.getType()).thenReturn(net.dv8tion.jda.api.entities.MessageType.INLINE_REPLY);
            when(h.message.getChannelId()).thenReturn(ChannelControlsTest.CHANNEL);
            var reference = mock(net.dv8tion.jda.api.entities.MessageReference.class);
            when(reference.getMessageId()).thenReturn("old");
            when(reference.getChannelId()).thenReturn(ChannelControlsTest.CHANNEL);
            when(h.message.getMessageReference()).thenReturn(reference);
            when(reference.resolve()).thenThrow(new IllegalStateException("deleted"));
            var sent = mock(Message.class);
            when(sent.getId()).thenReturn("sent");
            var done = new CountDownLatch(1);
            doAnswer(
                i -> {
                    i.<java.util.function.Consumer<Message>>getArgument(0).accept(sent);
                    done.countDown();
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            var history = new ChatHistory(directory.resolve("history"));
            var speakerSettings = new ResponseSettings(directory.resolve("response.properties"));
            speakerSettings.setSpeakerRole("owner", ROLE, "523456789012345678");
            SpeakerAboutContextTest.document(h.guild, "523456789012345678", "bound owner biography");
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                speakerSettings,
                history,
                "guide"
            )) {
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
            verify(transport, times(2))
                    .respond(
                        anyString(),
                        anyString(),
                        contains("bound owner biography"),
                        argThat(
                            turns -> {
                                String content = turns.stream()
                                        .filter(t -> "user".equals(t.get("role")))
                                        .findFirst()
                                        .orElseThrow()
                                        .get(
                                            "content"
                                        )
                                        .toString();
                                return content.contains("--- #相談 (channel_id="+ ChannelControlsTest.CHANNEL +") ---") &&
                                    content.contains("[発言者情報]") &&
                                    content.contains("\"identity\":\"" + ChannelControlsTest.GUILD + ":name:owner\"") &&
                                    content.contains("これについて <@" + mentioned + ">\n") &&
                                    content.contains("[ユーザーメンション情報]") &&
                                    content.contains(":role:" + guestRole) &&
                                    content.contains("\"message_id\":\"old\"") &&
                                    content.contains("unavailable");
                            }
                        ),
                        any(OpenAiTransport.Progress.class)
                    );
            String key = ChannelControlsTest.CHANNEL +
                "-" +
                UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            verify(transport).readPublicSources(anyString(), anyString(), eq(urls));
            String delivered = "answer\n\n出典:\nhttps://example.com/model-source";
            assertEquals(delivered, new ChatHistory(directory.resolve("history")).replyBody(key, "sent"));
            assertFalse(history.load(key).turns.toString().contains("discarded draft"));
            verify(h.message).reply(delivered);
            verify(h.message, never()).reply("discarded draft");
            assertTrue(history.load(key).turns.getFirst().get("content").toString().contains(":name:owner"));
            assertTrue(history.load(key).turns.getFirst().get("content").toString().contains(":role:" + guestRole));
            assertFalse(history.load(key).turns.toString().contains("bound owner biography"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void skippedChannelMentionsCompleteAiResponse(boolean threadMode, boolean roleMention) throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenReturn(threadMode ? CharacterReplyTest.REPLY.replace("[4]", "[]") : "answer");
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var h = event(USER, true, "mentioned-post", "question");
            h.controls.update(ChannelControlsTest.GUILD, "skipch", ChannelControlsTest.CHANNEL);
            if (roleMention) {
                h.mentionRole("GvD: 案内人");
            } else {
                h.mentionBot("<@" + GvdListenerTest.BOT + ">");
            }
            var settings = new ResponseSettings(directory.resolve("response.properties"));
            if (threadMode) {
                settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.THREAD);
            }
            var channel = h.messageEvent.getChannel();
            when(h.message.getChannel()).thenReturn(channel);
            when(h.message.getGuild()).thenReturn(h.guild);
            var post = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
            var sent = mock(Message.class);
            when(sent.getId()).thenReturn("sent");
            when(channel.sendMessage(anyString())).thenReturn(post);
            when(post.complete()).thenReturn(sent);
            doAnswer(
                i -> {
                    i.<java.util.function.Consumer<Message>>getArgument(0).accept(sent);
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            var gateway = new CharacterRoles.RoleGateway() {

                public boolean exists(String id) {
                    return true;
                }

                public String create(String name) {
                    return "456789012345678901";
                }
            };
            var done = new CountDownLatch(1);
            var history = new ChatHistory(directory.resolve("history"));
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                settings,
                history,
                "guide",
                guild -> gateway
            )) {
                ai.onResponseCompleted(done::countDown);
                new GvdListener(h.controls, ai).onMessageReceived(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
            verify(transport).respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            );
            if (threadMode) {
                verify(channel).sendMessage(contains("案内人"));
            } else {
                verify(h.message).reply("answer");
            }
            String key = ChannelControlsTest.CHANNEL +
                "-" +
                UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(List.of("mentioned-post"), history.load(key).ids);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "false,false,false", "false,true,false", "true,false,false", "true,true,false",
        "false,false,true", "false,true,true", "true,false,true", "true,true,true"
    })
    void visitorRateLimitExemptsOnlyMembersWithLinkedSpeakerRole(
        boolean threadMode,
        boolean roleMention,
        boolean linkedSpeaker
    ) throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenReturn(threadMode ? CharacterReplyTest.REPLY.replace("[4]", "[]") : "answer");
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var h = event(USER, false, "visitor-post", "question");
            var member = VisitorAccessTest.visitor();
            when(h.messageEvent.getMember()).thenReturn(member);
            when(h.guild.getMemberById(USER)).thenReturn(member);
            h.controls.update(ChannelControlsTest.GUILD, "skipch", ChannelControlsTest.CHANNEL);
            var settings = new ResponseSettings(directory.resolve("response.properties"));
            if (threadMode) {
                settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.THREAD);
            }
            String characterId = "456789012345678901";
            if (roleMention) {
                h.mentionRole("GvD: 案内人");
                when(h.message.getMentions().getRoles().getFirst().getId()).thenReturn(characterId);
                settings.putCharacter(new CharacterSpec("案内人", "案内人"), characterId);
            } else {
                h.mentionBot("<@" + GvdListenerTest.BOT + ">");
            }
            var channel = h.messageEvent.getChannel();
            when(h.message.getChannel()).thenReturn(channel);
            when(h.message.getGuild()).thenReturn(h.guild);
            var post = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
            var sent = mock(Message.class);
            when(sent.getId()).thenReturn("sent");
            when(channel.sendMessage(anyString())).thenReturn(post);
            when(post.complete()).thenReturn(sent);
            var second = event(USER, false, "visitor-second-post", "question");
            when(second.messageEvent.getMember()).thenReturn(member);
            when(second.guild.getMemberById(USER)).thenReturn(member);
            VisitorHistoryContextTest.history(h.guild, member, ChannelControlsTest.CHANNEL, "visitor-post");
            VisitorHistoryContextTest.history(second.guild, member, ChannelControlsTest.CHANNEL, "visitor-second-post");
            when(second.message.getChannel()).thenReturn(channel);
            when(second.message.getGuild()).thenReturn(second.guild);
            second.mentionBot("<@" + GvdListenerTest.BOT + ">");
            var throttled = new CountDownLatch(1);
            doAnswer(
                i -> {
                    i.<java.util.function.Consumer<Message>>getArgument(0).accept(sent);
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            doAnswer(
                i -> {
                    i.<java.util.function.Consumer<Message>>getArgument(0).accept(sent);
                    throttled.countDown();
                    return null;
                }
            ).when(second.reply).queue(any(), any());
            var gateway = new CharacterRoles.RoleGateway() {

                public boolean exists(String id) {
                    return true;
                }

                public String create(String name) {
                    return characterId;
                }
            };
            var done = new CountDownLatch(1);
            var access = new AiAccess(directory, ROLE);
            access.visitors.setChannel(ChannelControlsTest.CHANNEL);
            access.visitors.setChannel(OTHER_CHANNEL);
            assertFalse(access.permits(member));
            try (var ai = new AiConversation(
                access,
                h.controls,
                session,
                transport,
                settings,
                new ChatHistory(directory.resolve("history")),
                "guide",
                guild -> gateway
            )) {
                ai.onResponseCompleted(done::countDown);
                var listener = new GvdListener(h.controls, ai);
                listener.onMessageReceived(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
                // The first call consumed a visitor slot. A different registered role grants no exemption.
                settings.setSpeakerRole("guest", linkedSpeaker ? USER : ROLE);
                var secondDone = new CountDownLatch(1);
                ai.onResponseCompleted(secondDone::countDown);
                listener.onMessageReceived(second.messageEvent);
                assertTrue((linkedSpeaker ? secondDone : throttled).await(5, TimeUnit.SECONDS));
            }
            verify(transport, times(linkedSpeaker ? 2 : 1)).respond(
                anyString(),
                anyString(),
                anyString(),
                argThat(turns -> {
                    String text = turns.stream().filter(turn -> "user".equals(turn.get("role")))
                            .findFirst().orElseThrow().get("content").toString();
                    return text.contains("[発言者情報]") && text.contains("\"accountId\":\"" + USER + "\"") &&
                        !text.contains(":name:owner");
                }),
                any(OpenAiTransport.Progress.class)
            );
            if(linkedSpeaker) {
                verify(second.message, never()).reply(contains("60秒"));
            } else {
                verify(second.message).reply(contains("60秒"));
            }
        }
    }

    void account(ChatGptAccounts accounts) throws Exception {
        var a = new ChatGptAccounts.Account();
        a.clientId = "oaiapp_shared";
        a.subject = "owner";
        a.accessToken = "access";
        a.refreshToken = "refresh";
        a.scope = "chatgpt.tokens.use.direct";
        a.expiresAt = Instant.now().plusSeconds(3600).getEpochSecond();
        a.model = "chosen";
        accounts.put(ChatGptAccounts.key(ChannelControlsTest.GUILD, "default"), a, true);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void malformedThreadReplyCanBeRetriedOnceByItsAuthorizedAuthor(boolean skippedMentionRetry) throws Exception {
        var calls = new AtomicInteger();
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var transport = new ApprovingTransport() {

            @Override
            public String respond(
                String token,
                String model,
                String instructions,
                List<Map<String, Object>> turns,
                OpenAiTransport.Progress progress
            ) {
                assertEquals(1, turns.size());
                assertEquals("user", turns.getFirst().get("role"));
                assertTrue(turns.getFirst().get("content").toString().endsWith("question\n[転送メッセージ・引用資料]\n資料"));
                assertTrue(turns.getFirst().get("timestamp_jst").toString().endsWith("+09:00 JST"));
                if (calls.incrementAndGet() == 1) {
                    return "invalid";
                }

                started.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return CharacterReplyTest.REPLY.replace("[4]", "[]");
            }
        };
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var h = event(USER, true, "post", "question");
            var settings = new ResponseSettings(directory.resolve("response.properties"));
            settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.THREAD);
            var history = new ChatHistory(directory.resolve("history"));
            var sent = mock(Message.class);
            when(sent.getId()).thenReturn("error-reply");
            var clear = mock(MessageEditAction.class, RETURNS_SELF);
            when(sent.editMessageComponents(anyCollection())).thenReturn(clear);
            var shown = new CountDownLatch(1);
            doAnswer(
                i -> {
                    java.util.function.Consumer<Message> success = i.getArgument(0);
                    success.accept(sent);
                    shown.countDown();
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            var gateway = new CharacterRoles.RoleGateway() {

                public boolean exists(String id) {
                    return true;
                }

                public String create(String name) {
                    return "456789012345678901";
                }
            };
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                settings,
                history,
                "guide",
                guild -> gateway
            )) {
                var forwarded = event(USER, true, "forward", "");
                var timestamp = OffsetDateTime.now();
                when(h.message.getTimeCreated()).thenReturn(timestamp);
                when(forwarded.message.getTimeCreated()).thenReturn(timestamp.plusNanos(100_000_000));
                when(forwarded.message.getMessageSnapshots()).thenReturn(List.of(MessageInputTest.snapshot("資料")));
                var listener = new GvdListener(h.controls, ai);
                listener.onMessageReceived(h.messageEvent);
                listener.onMessageReceived(forwarded.messageEvent);
                assertTrue(shown.await(5, TimeUnit.SECONDS));
                assertEquals(1, calls.get());
                assertTrue(settings.characters().isEmpty());
                assertFalse(java.nio.file.Files.exists(directory.resolve("history")));
                var row = org.mockito.ArgumentCaptor.forClass(
                    net.dv8tion.jda.api.components.MessageTopLevelComponent.class
                );
                verify(h.reply).addComponents(row.capture());
                var button = (Button) ((ActionRow) row.getValue()).getComponents().getFirst();
                assertEquals("再送", button.getLabel());
                var click = mock(ButtonInteractionEvent.class);
                when(click.getComponentId()).thenReturn(button.getCustomId());
                var channel = h.messageEvent.getChannel();
                var member = h.messageEvent.getMember();
                var revoked = AiAccessTest.member(false);
                when(click.isFromGuild()).thenReturn(true);
                when(click.getGuild()).thenReturn(h.guild);
                when(click.getChannel()).thenReturn(channel);
                when(click.getMessageId()).thenReturn("error-reply");
                when(click.getMessage()).thenReturn(sent);
                when(click.getUser()).thenReturn(h.user);
                when(click.getMember()).thenReturn(member);
                var notice = mock(ReplyCallbackAction.class, RETURNS_SELF);
                when(click.reply(anyString())).thenReturn(notice);
                // Other users, revoked access, changed mode, skipped channels and mismatched messages
                // cannot consume the retry.

                var other = mock(net.dv8tion.jda.api.entities.User.class);
                when(other.getId()).thenReturn("other");
                when(click.getUser()).thenReturn(other);
                listener.onButtonInteraction(click);

                when(click.getUser()).thenReturn(h.user);
                when(click.getMember()).thenReturn(revoked);
                listener.onButtonInteraction(click);

                when(click.getMember()).thenReturn(member);
                settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.QA);

                listener.onButtonInteraction(click);
                settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.THREAD);
                h.controls.update(ChannelControlsTest.GUILD, "skipch", ChannelControlsTest.CHANNEL);

                listener.onButtonInteraction(click);
                h.controls.update(ChannelControlsTest.GUILD, "readch", ChannelControlsTest.CHANNEL);
                when(click.getMessageId()).thenReturn("other-reply");

                listener.onButtonInteraction(click);

                when(click.getMessageId()).thenReturn("error-reply");
                verify(click, never()).deferReply(anyBoolean());

                assertEquals(1, calls.get());
                if (skippedMentionRetry) {
                    h.mentionRole("GvD: 案内人");
                    h.controls.update(ChannelControlsTest.GUILD, "skipch", ChannelControlsTest.CHANNEL);
                }
                var deferred = mock(ReplyCallbackAction.class);
                when(click.deferReply(true)).thenReturn(deferred);
                var hook = mock(InteractionHook.class);
                var edit = mock(WebhookMessageEditAction.class, RETURNS_SELF);
                when(hook.editOriginal(anyString())).thenReturn(edit);
                // An acknowledgement failure leaves the same button usable.

                doAnswer(
                    i -> {
                        java.util.function.Consumer<Throwable> failure = i.getArgument(1);
                        failure.accept(new IllegalStateException());
                        return null;
                    }
                ).when(deferred).queue(any(), any());

                listener.onButtonInteraction(click);

                assertEquals(1, calls.get());
                doAnswer(
                    i -> {
                        java.util.function.Consumer<InteractionHook> success = i.getArgument(0);
                        success.accept(hook);
                        return null;
                    }
                ).when(deferred).queue(any(), any());
                var finished = new CountDownLatch(1);
                ai.onResponseCompleted(finished::countDown);
                var postAction = mock(
                    net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class,
                    RETURNS_SELF
                );
                when(channel.sendMessage(anyString())).thenReturn(postAction);
                when(postAction.complete()).thenReturn(sent);
                when(h.message.getChannel()).thenReturn(channel);
                when(h.message.getGuild()).thenReturn(h.guild);

                listener.onButtonInteraction(click);
                assertTrue(started.await(5, TimeUnit.SECONDS));

                listener.onButtonInteraction(click);
                assertEquals(2, calls.get());
                verify(sent).editMessageComponents(anyCollection());
                release.countDown();
                assertTrue(finished.await(5, TimeUnit.SECONDS));
                verify(channel).sendMessage(contains("2：案内人"));
                String key = ChannelControlsTest.CHANNEL +
                    "-" +
                    UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(List.of("post", "forward"), history.load(key).ids);
                assertEquals(3, history.load(key).nextPost);
                when(click.getComponentId()).thenReturn(AiConversation.RETRY_PREFIX + "unknown");

                listener.onButtonInteraction(click);
                verify(click, atLeastOnce()).reply(contains("期限切れ"));

                assertEquals(2, calls.get());
            } finally {
                release.countDown();
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { false, true })
    void forwardedContentReachesProviderAndPersistedHistory(boolean attachmentOnly) throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenReturn("answer");
        var h = event(USER, true, "forward", "");
        var snapshot = attachmentOnly ? MessageInputTest.snapshot(
            "",
            AttachmentInputTest.attachment("photo.png", "image/png", new byte[] { 1, 2, 3 })
        ) : MessageInputTest.snapshot("転送本文 <#123456789012345678>");
        when(h.message.getMessageSnapshots()).thenReturn(List.of(snapshot));
        var done = new CountDownLatch(1);
        doAnswer(
            i -> {
                done.countDown();
                return null;
            }
        ).when(h.reply).queue(any(), any());
        var history = new ChatHistory(directory.resolve("history"));
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                history,
                "guide"
            )) {
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
        }
        var captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(transport).respond(
            eq("access"),
            eq("chosen"),
            contains("転送メッセージは引用資料"),
            captor.capture(),
            any(OpenAiTransport.Progress.class)
        );
        String json = ChatGptAccounts.JSON.writeValueAsString(captor.getValue());
        assertTrue(json.contains(attachmentOnly ? "data:image/png;base64,AQID" : "転送本文"));
        verify(h.guild, never()).getGuildChannelById("123456789012345678");
        verify(h.message).reply("answer");
        String key = ChannelControlsTest.CHANNEL +
            "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(captor.getValue().getFirst(), history.load(key).turns.getFirst());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "false, false, false", "true, false, false", "false, true, false",
        "false, false, true", "true, false, true", "false, true, true"
    })
    void bundledForwardSourceContextIsRefetchedWithCurrentPermissionsAndNotPersisted(
        boolean forwardFirst, boolean inlineNote, boolean omittedGuild
    ) throws Exception {
        var captured = new AtomicReference<List<Map<String, Object>>>();
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenAnswer(
            i -> {
                captured.set(List.copyOf(i.getArgument(3)));
                return "answer";
            }
        );
        var note = event(USER, true, "note-context", "説明して");
        var forwarded = event(USER, true, "forward-context", "");
        var forwardedTime = note.message.getTimeCreated().plusNanos(100_000_000);
        when(forwarded.message.getTimeCreated()).thenReturn(forwardedTime);
        var source = new ForwardSourceContextTest();
        source.source(
            ForwardSourceContextTest.post(100, "元の資料"),
            List.of(ForwardSourceContextTest.post(99, "前の相談")),
            List.of(ForwardSourceContextTest.post(101, "当初の結論"))
        );
        String guildId = note.guild.getId();
        when(source.ref.getGuildId()).thenReturn(omittedGuild ? "0" : guildId);
        var snapshot = MessageInputTest.snapshot("転送コピー");
        when(forwarded.message.getMessageSnapshots()).thenReturn(List.of(snapshot));
        when(forwarded.message.getMessageReference()).thenReturn(source.ref);
        if (inlineNote) {
            when(note.message.getMessageSnapshots()).thenReturn(List.of(snapshot));
            when(note.message.getMessageReference()).thenReturn(source.ref);
        }
        when(note.guild.getGuildChannelById("channel")).thenReturn(source.channel);
        when(note.guild.getSelfMember()).thenReturn(source.bot);
        when(
            note.messageEvent.getMember().hasPermission(
                source.channel,
                net.dv8tion.jda.api.Permission.VIEW_CHANNEL,
                net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
            )
        ).thenReturn(true);
        var follow = event(USER, true, "forward-follow-up", "その後は？");
        var revoked = event(USER, true, "forward-revoked", "その前は？");
        var destination = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var actualForward = inlineNote ? note.message : forwarded.message;
        for(var post : inlineNote ? List.of(note.message) : List.of(note.message, forwarded.message)) {
            when(post.getChannelId()).thenReturn(ChannelControlsTest.CHANNEL);
            @SuppressWarnings("unchecked")
            net.dv8tion.jda.api.requests.RestAction<Message> retrieve =
                mock(net.dv8tion.jda.api.requests.RestAction.class, RETURNS_SELF);
            when(destination.retrieveMessageById(post.getId())).thenReturn(retrieve);
            when(retrieve.complete()).thenReturn(post);
        }
        when(source.bot.hasPermission(
            destination, net.dv8tion.jda.api.Permission.VIEW_CHANNEL, net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
        )).thenReturn(true);
        for(var next : List.of(follow, revoked)) {
            when(next.guild.getGuildChannelById(ChannelControlsTest.CHANNEL)).thenReturn(destination);
            when(next.guild.getGuildChannelById("channel")).thenReturn(source.channel);
            when(next.guild.getSelfMember()).thenReturn(source.bot);
            var member = next.messageEvent.getMember();
            when(member.hasPermission(
                destination, net.dv8tion.jda.api.Permission.VIEW_CHANNEL, net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
            )).thenReturn(true);
            when(member.hasPermission(
                source.channel, net.dv8tion.jda.api.Permission.VIEW_CHANNEL, net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
            )).thenReturn(next == follow);
        }
        var done = new CountDownLatch(1);
        doAnswer(
            i -> {
                done.countDown();
                return null;
            }
        ).when(note.reply).queue(any(), any());
        var followed = new CountDownLatch(1);
        doAnswer(i -> { followed.countDown(); return null; }).when(follow.reply).queue(any(), any());
        var revokedDone = new CountDownLatch(1);
        doAnswer(i -> { revokedDone.countDown(); return null; }).when(revoked.reply).queue(any(), any());
        var history = new ChatHistory(directory.resolve("history"));
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                note.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                history,
                "guide"
            )) {
                var listener = new GvdListener(note.controls, ai);
                if (inlineNote) {
                    listener.onMessageReceived(note.messageEvent);
                } else {
                    listener.onMessageReceived((forwardFirst ? forwarded : note).messageEvent);
                    listener.onMessageReceived((forwardFirst ? note : forwarded).messageEvent);
                }
                assertTrue(done.await(5, TimeUnit.SECONDS));
                String initial = ChatGptAccounts.JSON.writeValueAsString(captured.get());
                assertTrue(initial.contains("説明して"));
                assertTrue(initial.contains("転送コピー"));
                assertTrue(initial.contains("前の相談"));
                assertTrue(initial.contains("当初の結論"));

                source.source(
                    ForwardSourceContextTest.post(100, "元の資料"),
                    List.of(ForwardSourceContextTest.post(99, "前の相談")),
                    List.of(ForwardSourceContextTest.post(101, "編集後の結論"))
                );
                ai.accept(follow.messageEvent);
                assertTrue(followed.await(5, TimeUnit.SECONDS));
                String continuation = ChatGptAccounts.JSON.writeValueAsString(captured.get());
                assertTrue(continuation.contains("転送コピー"));
                assertTrue(continuation.contains("前の相談"));
                assertTrue(continuation.contains("編集後の結論"));
                assertFalse(continuation.contains("当初の結論"));
                assertTrue(continuation.contains("message_id=" + actualForward.getId()));

                clearInvocations(source.channel);
                ai.accept(revoked.messageEvent);
                assertTrue(revokedDone.await(5, TimeUnit.SECONDS));
                String unavailable = ChatGptAccounts.JSON.writeValueAsString(captured.get());
                assertTrue(unavailable.contains("転送コピー"));
                assertTrue(unavailable.contains("未取得"));
                assertFalse(unavailable.contains("前の相談"));
                assertFalse(unavailable.contains("編集後の結論"));
                verify(source.channel, never()).retrieveMessageById("100");
            }
        }
        verify(transport, times(3)).respond(
            eq("access"),
            eq("chosen"),
            anyString(),
            anyList(),
            any(OpenAiTransport.Progress.class)
        );
        String key = ChannelControlsTest.CHANNEL +
            "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String persisted = ChatGptAccounts.JSON.writeValueAsString(history.load(key).turns);
        assertTrue(persisted.contains("転送コピー"));
        assertFalse(persisted.contains("前の相談"));
        assertFalse(persisted.contains("編集後の結論"));
        verify(note.message).reply("answer");
    }

    @Test
    void replyNeighborhoodReachesProviderButIsNotPersisted() throws Exception {
        var captured = new AtomicReference<List<Map<String, Object>>>();
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenAnswer(
            i -> {
                captured.set(List.copyOf(i.getArgument(3)));
                return "answer";
            }
        );
        var note = event(USER, true, "note-context", "説明して");
        var source = new ForwardSourceContextTest();
        source.source(
            ForwardSourceContextTest.post(100, "元の資料"),
            List.of(ForwardSourceContextTest.post(99, "前の相談")),
            List.of(ForwardSourceContextTest.post(101, "後の結論"))
        );
        when(note.message.getType()).thenReturn(net.dv8tion.jda.api.entities.MessageType.INLINE_REPLY);
        when(note.message.getChannelId()).thenReturn("channel");
        var jda = note.messageEvent.getJDA();
        when(note.message.getJDA()).thenReturn(jda);
        when(note.message.getMessageReference()).thenReturn(source.ref);
        var target = ForwardSourceContextTest.post(100, "元の資料");
        when(note.message.getReferencedMessage()).thenReturn(target);
        when(note.guild.getGuildChannelById("channel")).thenReturn(source.channel);
        when(note.guild.getSelfMember()).thenReturn(source.bot);
        when(
            note.messageEvent.getMember().hasPermission(
                source.channel,
                net.dv8tion.jda.api.Permission.VIEW_CHANNEL,
                net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
            )
        ).thenReturn(true);
        var done = new CountDownLatch(1);
        doAnswer(
            i -> {
                done.countDown();
                return null;
            }
        ).when(note.reply).queue(any(), any());
        var history = new ChatHistory(directory.resolve("history"));
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                note.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                history,
                "guide"
            )) {
                ai.accept(note.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
        }
        verify(transport).respond(
            eq("access"),
            eq("chosen"),
            anyString(),
            anyList(),
            any(OpenAiTransport.Progress.class)
        );
        String json = ChatGptAccounts.JSON.writeValueAsString(captured.get());
        assertTrue(json.contains("説明して"));
        assertTrue(json.contains("返信先の前後コンテキスト"));
        assertTrue(json.contains("前の相談"));
        assertTrue(json.contains("後の結論"));
        String key = ChannelControlsTest.CHANNEL +
            "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String persisted = ChatGptAccounts.JSON.writeValueAsString(history.load(key).turns);
        assertFalse(persisted.contains("返信先の前後コンテキスト"));
        assertFalse(persisted.contains("前の相談"));
        verify(note.message).reply("answer");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { false, true })
    void providerProgressIsClearedOnlyAfterDiscordOutput(boolean ng) throws Exception {
        var h = event(USER, true, "progress", "question");
        var stages = new CopyOnWriteArrayList<String>();
        when(h.reaction.submit()).thenReturn(CompletableFuture.completedFuture(null));
        when(h.message.removeReaction(any(net.dv8tion.jda.api.entities.emoji.Emoji.class))).thenReturn(h.reaction);
        doAnswer(
            i -> {
                stages.add("+" + i.<net.dv8tion.jda.api.entities.emoji.Emoji>getArgument(0).getName());
                return h.reaction;
            }
        ).when(h.message).addReaction(any(net.dv8tion.jda.api.entities.emoji.Emoji.class));
        doAnswer(
            i -> {
                stages.add("-" + i.<net.dv8tion.jda.api.entities.emoji.Emoji>getArgument(0).getName());
                return h.reaction;
            }
        ).when(h.message).removeReaction(any(net.dv8tion.jda.api.entities.emoji.Emoji.class));
        var queued = new CountDownLatch(1);
        var delivery = new AtomicReference<java.util.function.Consumer<Message>>();
        doAnswer(
            i -> {
                delivery.set(i.getArgument(0));
                queued.countDown();
                return null;
            }
        ).when(h.reply).queue(any(), any());
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenAnswer(
            i -> {
                var progress = i.<OpenAiTransport.Progress>getArgument(4);
                progress.sent();
                if (ng) {
                    progress.failed();
                    throw new ChatGptException("rate_limit_exceeded", 429);
                }
                progress.receiving();
                return "answer";
            }
        );
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                ai.accept(h.messageEvent);
                assertTrue(queued.await(5, TimeUnit.SECONDS));
                assertEquals(List.of("+👀", "+📨", "-👀", ng ? "+❌" : "+⤵️", "-📨"), stages);
                delivery.get().accept(h.message);
                assertEquals(ng ? "-❌" : "-⤵️", stages.getLast());
            }
        }
    }

    @Test
    void separateForwardAndNoteBecomeOneTurnAndBothIdsPreventReprocessing() throws Exception {
        for (boolean forwardFirst : List.of(false, true)) {
            var transport = approvingTransport();
            var request = new AtomicReference<List<Map<String, Object>>>();
            when(
                transport.respond(
                    anyString(),
                    anyString(),
                    anyString(),
                    anyList(),
                    any(OpenAiTransport.Progress.class)
                )
            ).thenAnswer(
                i -> {
                    request.set(List.copyOf(i.getArgument(3)));
                    return "answer";
                }
            );
            var path = directory.resolve("pair-" + forwardFirst);
            try (var accounts = new ChatGptAccounts(path.resolve("auth"));
                var session = new ChatGptSession(accounts, transport, 0)) {
                account(accounts);
                var note = event(USER, true, "note-" + forwardFirst, "説明して");
                var forward = event(USER, true, "forward-" + forwardFirst, "");
                var time = OffsetDateTime.now();
                when(note.message.getTimeCreated()).thenReturn(time);
                when(forward.message.getTimeCreated()).thenReturn(time.plusNanos(100_000_000));
                when(forward.message.getMessageSnapshots()).thenReturn(List.of(MessageInputTest.snapshot("資料")));
                var history = new ChatHistory(path.resolve("history"));
                var done = new CountDownLatch(1);
                doAnswer(
                    i -> {
                        done.countDown();
                        return null;
                    }
                ).when(note.reply).queue(any(), any());
                try (var ai = new AiConversation(
                    new AiAccess(directory, ROLE),
                    note.controls,
                    session,
                    transport,
                    new ResponseSettings(path.resolve("mode.properties")),
                    history,
                    "guide"
                )) {
                    ai.accept((forwardFirst ? forward : note).messageEvent);
                    ai.accept((forwardFirst ? note : forward).messageEvent);
                    assertTrue(done.await(5, TimeUnit.SECONDS));
                    assertEquals(
                        List.of(ChatTimestamps.turn("user", request.get().getFirst().get("content"), time)),
                        request.get()
                    );
                    assertTrue(request.get().getFirst().get("content").toString()
                            .endsWith("[発言本文]\n説明して\n[転送メッセージ・引用資料]\n資料"));
                    verify(forward.message, never()).reply(anyString());
                    String key = ChannelControlsTest.CHANNEL +
                        "-" +
                        UUID.nameUUIDFromBytes(
                            "oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8)
                        );
                    var saved = history.load(key);
                    assertTrue(saved.ids.containsAll(List.of(note.message.getId(), forward.message.getId())));
                    assertEquals(2, saved.turns.size());
                    ai.accept(forward.messageEvent);
                    ai.switchMode(note.guild, note.messageEvent.getChannel(), ResponseMode.QA).get(
                        5,
                        TimeUnit.SECONDS
                    );
                }
                try (var ai = new AiConversation(
                    new AiAccess(directory, ROLE),
                    forward.controls,
                    session,
                    transport,
                    new ResponseSettings(path.resolve("mode.properties")),
                    history,
                    "guide"
                )) {
                    ai.accept(forward.messageEvent);
                    ai.switchMode(forward.guild, forward.messageEvent.getChannel(), ResponseMode.QA).get(
                        5,
                        TimeUnit.SECONDS
                    );
                }
                verify(transport, times(1)).respond(
                    anyString(),
                    anyString(),
                    anyString(),
                    anyList(),
                    any(OpenAiTransport.Progress.class)
                );
            }
        }
    }

    @Test
    void unreadableForwardDoesNotDiagnoseIntentOrCallProvider() throws Exception {
        var transport = approvingTransport();
        var h = event(USER, true, "empty", "");
        when(h.message.getMessageSnapshots()).thenReturn(List.of(MessageInputTest.snapshot("")));
        var done = new CountDownLatch(1);
        doAnswer(
            i -> {
                done.countDown();
                return null;
            }
        ).when(h.reply).queue(any(), any());
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
        }
        verify(transport, never()).respond(
            anyString(),
            anyString(),
            anyString(),
            anyList(),
            any(OpenAiTransport.Progress.class)
        );
        verify(h.message).reply(argThat((String text) -> text.contains("再投稿") && !text.contains("Intent")));
        assertFalse(java.nio.file.Files.exists(directory.resolve("history")));
    }

    @Test
    void modeSwitchStartsAtOneAndQaDoesNotGenerate() throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenReturn("新しい雑談スレ");
        var h = event(USER, true, "source", "question");
        var channel = h.messageEvent.getChannel();
        var action = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        when(channel.sendMessage(anyString())).thenReturn(action);
        var sent = mock(Message.class);
        when(sent.getId()).thenReturn("987654321098765432");
        when(action.complete()).thenReturn(sent);
        var settings = new ResponseSettings(directory.resolve("mode.properties"));
        var history = new ChatHistory(directory.resolve("history"));
        String key = ChannelControlsTest.CHANNEL +
            "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var old = history.load(key);
        old.nextPost = 42;
        old.postMessages.put(1L, "old-first");
        old.postMessages.put(41L, "old-last");
        old.turns.add(Map.of("role", "user", "content", "以前の話題"));
        history.save(key, old);
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                settings,
                history,
                "guide"
            )) {
                assertTrue(
                    ai.switchMode(h.guild, channel, ResponseMode.THREAD).get(5, TimeUnit.SECONDS).contains(">>1")
                );
                verify(channel).sendMessage("## 新しい雑談スレ\n>>1");
                var restarted = history.load(key);
                assertEquals(2, restarted.nextPost);
                assertEquals(Map.of(1L, "987654321098765432"), restarted.postMessages);
                assertEquals("## 新しい雑談スレ\n>>1", restarted.turns.get(1).get("content"));
                assertEquals(ResponseMode.THREAD, settings.mode(channel.getId()));
                assertEquals(
                    "この場所の応答モードを qa に保存しました。",
                    ai.switchMode(h.guild, channel, ResponseMode.QA).get(5, TimeUnit.SECONDS)
                );
                assertEquals(ResponseMode.QA, settings.mode(channel.getId()));
                verify(transport, times(1)).respond(
                    anyString(),
                    anyString(),
                    anyString(),
                    anyList(),
                    any(OpenAiTransport.Progress.class)
                );
                // Re-entering thread resets the number again, including across a persisted history reload.

                ai.switchMode(h.guild, channel, ResponseMode.THREAD).get(5, TimeUnit.SECONDS);
                assertEquals(2, history.load(key).nextPost);
                verify(channel, times(2)).sendMessage("## 新しい雑談スレ\n>>1");
            }
        }
    }

    @Test
    void qaReadsBackTitleWithoutCallingAiOrLoadingAnAccount() throws Exception {
        var transport = approvingTransport();
        var h = event(USER, true, "source", "question");
        try (var ai = new AiConversation(
            new AiAccess(directory, ROLE),
            h.controls,
            null,
            transport,
            new ResponseSettings(directory.resolve("mode.properties")),
            new ChatHistory(directory.resolve("history")),
            "guide"
        )) {
            assertEquals(
                "この場所の応答モードを qa に保存しました。\n指定タイトル <@123>",
                ai.switchMode(h.guild, h.messageEvent.getChannel(), ResponseMode.QA, "指定タイトル <@123>").get(
                    5,
                    TimeUnit.SECONDS
                )
            );
            verifyNoInteractions(transport);
            verify(h.messageEvent.getChannel(), never()).sendMessage(anyString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = { "chosen", "" })
    void specifiedTitleStartsWithBareMarkerWithoutCallingAi(String model) throws Exception {
        var transport = approvingTransport();
        var h = event(USER, true, "source", "question");
        var channel = h.messageEvent.getChannel();
        var action = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        when(channel.sendMessage(anyString())).thenReturn(action);
        var sent = mock(Message.class);
        when(sent.getId()).thenReturn("987654321098765432");
        when(action.complete()).thenReturn(sent);
        var history = new ChatHistory(directory.resolve("history"));
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var accountKey = ChatGptAccounts.key(ChannelControlsTest.GUILD, "default");
            var account = accounts.get(accountKey);
            account.model = model;
            accounts.put(accountKey, account, true);
            when(h.guild.getTextChannelsByName("agents", false)).thenReturn(List.of());
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("mode.properties")),
                history,
                "guide"
            )) {
                String result = ai.switchMode(h.guild, channel, ResponseMode.THREAD, "指定したスレタイ").get(
                    5,
                    TimeUnit.SECONDS
                );
                String firstPost = "## 指定したスレタイ\n>>1";
                verify(channel).sendMessage(firstPost);
                verifyNoInteractions(transport);
                String key = ChannelControlsTest.CHANNEL +
                    "-" +
                    UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var saved = history.load(key);
                assertEquals(2, saved.nextPost);
                assertEquals(Map.of(1L, sent.getId()), saved.postMessages);
                assertEquals(firstPost, saved.turns.get(1).get("content"));
                assertTrue(result.contains("リセットしました"));
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = { "overloaded", "io", "blank", "long" })
    void failedThreadTitleRestartsWithFixedFirstPost(String failure) throws Exception {
        var transport = approvingTransport();
        var response = when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        );
        switch(failure) {
            case "overloaded" ->
                response.thenThrow(new ChatGptException("server_is_overloaded", 200));
            case "io" ->
                response.thenThrow(new java.io.IOException("secret upstream"));
            case "blank" ->
                response.thenReturn(" ");
            default ->
                response.thenReturn("a".repeat(101));
        }
        var h = event(USER, true, "source", "question");
        var channel = h.messageEvent.getChannel();
        var action = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        when(channel.sendMessage(anyString())).thenReturn(action);
        var sent = mock(Message.class);
        when(sent.getId()).thenReturn("987654321098765432");
        when(action.complete()).thenReturn(sent);
        var settings = new ResponseSettings(directory.resolve("mode.properties"));
        var history = new ChatHistory(directory.resolve("history"));
        String key = ChannelControlsTest.CHANNEL +
            "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var old = history.load(key);
        old.nextPost = 42;
        old.postMessages.put(1L, "old-first");
        old.postMessages.put(41L, "old-last");
        old.turns.add(Map.of("role", "user", "content", "以前の話題"));
        history.save(key, old);
        var completed = new AtomicInteger();
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                settings,
                history,
                "guide"
            )) {
                ai.onResponseCompleted(completed::incrementAndGet);
                String result = ai.switchMode(h.guild, channel, ResponseMode.THREAD).get(5, TimeUnit.SECONDS);
                assertTrue(result.contains("「新しいスレ」で開始し、安価をリセットしました"));
                assertFalse(result.contains("secret"));
                assertFalse(result.contains("スレ開始は完了していません"));
                String expectedPost = "## 新しいスレ\n>>1";
                verify(channel).sendMessage(expectedPost);
                verify(action).setAllowedMentions(List.of());
                verify(transport, times(1)).respond(
                    anyString(),
                    anyString(),
                    anyString(),
                    anyList(),
                    any(OpenAiTransport.Progress.class)
                );
                var restarted = new ChatHistory(directory.resolve("history")).load(key);
                assertEquals(2, restarted.nextPost);
                assertEquals(Map.of(1L, "987654321098765432"), restarted.postMessages);
                assertEquals(2, restarted.turns.size());
                assertEquals(expectedPost, restarted.turns.get(1).get("content"));
                assertEquals(ResponseMode.THREAD, settings.mode(channel.getId()));
                assertEquals(1, completed.get());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { false, true })
    void failedFallbackSendOrSaveDoesNotResetExistingReferencesOrClaimSuccess(boolean failSave) throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenThrow(new java.io.IOException("secret upstream"));
        var h = event(USER, true, "source", "question");
        var action = mock(net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class, RETURNS_SELF);
        when(h.messageEvent.getChannel().sendMessage(anyString())).thenReturn(action);
        var settings = new ResponseSettings(directory.resolve("mode.properties"));
        var history = new ChatHistory(directory.resolve("history"));
        String key = ChannelControlsTest.CHANNEL +
            "-" +
            UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var old = history.load(key);
        old.nextPost = 42;
        old.postMessages.put(1L, "old-first");
        history.save(key, old);
        if (failSave) {
            var sent = mock(Message.class);
            when(sent.getId()).thenReturn("987654321098765432");
            when(action.complete()).thenAnswer(
                i -> {
                    java.nio.file.Files.move(directory.resolve("history"), directory.resolve("history-backup"));
                    java.nio.file.Files.writeString(directory.resolve("history"), "block history writes");
                    return sent;
                }
            );
        } else {
            when(action.complete()).thenThrow(new IllegalStateException("secret discord"));
        }
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                settings,
                history,
                "guide"
            )) {
                String result = ai.switchMode(h.guild, h.messageEvent.getChannel(), ResponseMode.THREAD).get(
                    5,
                    TimeUnit.SECONDS
                );
                assertTrue(result.contains("完了できませんでした"));
                assertFalse(result.contains("secret"));
                var retained = new ChatHistory(directory.resolve(failSave ? "history-backup" : "history")).load(
                    key
                );
                assertEquals(42, retained.nextPost);
                assertEquals("old-first", retained.postMessages.get(1L));
                verify(h.messageEvent.getChannel()).sendMessage("## 新しいスレ\n>>1");
                assertFalse(result.contains("リセットしました"));
            }
        }
    }

    @Test
    void threadCreatesAndReusesRolesWithPersistentNumbersAndMentionContext() throws Exception {
        var calls = new AtomicInteger();
        var prompt = new AtomicReference<String>();
        var transport = new ApprovingTransport() {

            @Override
            public String respond(
                String token,
                String model,
                String instructions,
                List<Map<String, Object>> turns,
                OpenAiTransport.Progress progress
            ) {
                prompt.set(instructions);
                int n = calls.incrementAndGet();
                progress.sources(List.of("https://example.com/source"));
                assertTrue(
                    ChatGptAccounts.JSON.valueToTree(turns).toString().contains("data:image/png;base64,AQID")
                );
                return CharacterReplyTest.REPLY.replace("[4]", n == 1 ? "[]" : "[1]").replace(
                    "説明します。",
                    n == 1 ? "説明します。" : "説明します。 https://example.com/source"
                );
            }
        };
        var created = new AtomicInteger();
        var completed = new AtomicInteger();
        var gateway = new CharacterRoles.RoleGateway() {

            public boolean exists(String id) {
                return "456789012345678901".equals(id);
            }

            public String create(String name) {
                assertEquals("GvD: 案内人", name);
                created.incrementAndGet();
                return "456789012345678901";
            }
        };
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var access = new AiAccess(directory, ROLE);
            for (int n=1; n<=2; n++) {
                var h = event(USER, true, "post-" + n, "question");
                if (n == 1) {
                    var image = AttachmentInputTest.attachment("photo.png", "image/png", new byte[] { 1, 2, 3 });
                    when(h.message.getAttachments()).thenReturn(List.of(image));
                }
                var settings = new ResponseSettings(directory.resolve("response.properties"));
                settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.THREAD);
                if (n == 2) {
                    var role = mock(net.dv8tion.jda.api.entities.Role.class);
                    when(role.getId()).thenReturn("456789012345678901");
                    when(h.message.getMentions().getRoles()).thenReturn(List.of(role));
                }
                var channel = h.messageEvent.getChannel();
                when(h.message.getChannel()).thenReturn(channel);
                when(h.message.getGuild()).thenReturn(h.guild);
                var postAction = mock(
                    net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class,
                    RETURNS_SELF
                );
                when(h.messageEvent.getChannel().sendMessage(anyString())).thenReturn(postAction);
                var sent = mock(Message.class);
                when(sent.getId()).thenReturn("98765432109876543" + n);
                String key = ChannelControlsTest.CHANNEL +
                    "-" +
                    UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                Path historyFile = directory.resolve("history").resolve(key + ".json");
                when(postAction.complete()).thenAnswer(
                    i -> {
                        assertTrue(java.nio.file.Files.size(historyFile) > 0);
                        return sent;
                    }
                );
                try (var ai = new AiConversation(
                    access,
                    h.controls,
                    session,
                    transport,
                    settings,
                    new ChatHistory(directory.resolve("history")),
                    "guide",
                    guild -> gateway
                )) {
                    ai.onResponseCompleted(completed::incrementAndGet);
                    ai.accept(h.messageEvent);
                    int expected = n;
                    assertTimeoutPreemptively(
                        Duration.ofSeconds(5),
                        () -> {
                            while (completed.get() < expected) {
                                Thread.sleep(10);
                            }
                        }
                    );
                }
                verify(h.message).reply(startsWith((2 * n - 1) + ">> 説明を求めている。"));
                verify(h.messageEvent.getChannel()).sendMessage(contains((2 * n) + "：案内人 <@&456789012345678901>"));
                if (n == 1) {
                    verify(h.messageEvent.getChannel()).sendMessage("出典:\nhttps://example.com/source");
                } else {
                    verify(h.messageEvent.getChannel(), never()).sendMessage("出典:\nhttps://example.com/source");
                }
                verify(postAction, never()).setMessageReference(anyString());
                if (n == 2) {
                    verify(h.messageEvent.getChannel()).sendMessage(
                        contains("[>>1](https://discord.com/channels/")
                    );
                }
                assertEquals(1, settings.characters().size());
            }
            assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> {
                    while (completed.get() != 2) {
                        Thread.sleep(10);
                    }
                }
            );
            assertEquals(1, created.get());
            assertEquals(2, calls.get());
            assertTrue(prompt.get().contains("server background"));
            assertTrue(prompt.get().contains("server guidance"));
            assertFalse(prompt.get().contains("server user profile"));
            assertTrue(prompt.get().contains("server reference material"));
            assertTrue(prompt.get().contains("Web検索ツールを利用できます"));
            assertFalse(prompt.get().contains("Web閲覧・記憶検索・外部操作ツールはありません"));
            assertTrue(prompt.get().contains("先頭レス番号: 4"));
            assertTrue(prompt.get().contains("今回メンションされたキャラ名: [\"案内人\"]"));
            String key = ChannelControlsTest.CHANNEL +
                "-" +
                UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var saved = new ChatHistory(directory.resolve("history")).load(key);
            assertEquals(5, saved.nextPost);
            assertEquals(4, saved.turns.size());
            assertTrue(saved.turns.get(1).get("content").toString().contains("\"characters\""));
        }
    }

    @Test
    void failedRoleCreationDoesNotCommitAnswerOrAdvanceNumbers() throws Exception {
        var transport = new ApprovingTransport() {

            @Override
            public String respond(
                String token,
                String model,
                String instructions,
                List<Map<String, Object>> turns,
                OpenAiTransport.Progress progress
            ) {
                return CharacterReplyTest.REPLY.replace("[4]", "[]");
            }
        };
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var h = event(USER, true, "post", "question");
            var settings = new ResponseSettings(directory.resolve("response.properties"));
            settings.setMode(ChannelControlsTest.CHANNEL, ResponseMode.THREAD);
            var gateway = new CharacterRoles.RoleGateway() {

                public boolean exists(String id) {
                    return false;
                }

                public String create(String name) {
                    throw new IllegalStateException("private details");
                }
            };
            var done = new CountDownLatch(1);
            var completed = new AtomicInteger();
            doAnswer(
                i -> {
                    done.countDown();
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                settings,
                new ChatHistory(directory.resolve("history")),
                "guide",
                guild -> gateway
            )) {
                ai.onResponseCompleted(completed::incrementAndGet);
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
                assertEquals(0, completed.get());
            }
            verify(h.message).reply(contains("ロール作成・保存を完了できません"));
            assertTrue(settings.characters().isEmpty());
            assertFalse(java.nio.file.Files.exists(directory.resolve("history")));
        }
    }

    @Test
    void twoDiscordUsersUseSharedAccountAndConversationSurvivesReopen() throws Exception {
        var input = new AtomicReference<List<Map<String, Object>>>();
        var calls = new AtomicInteger();
        var transport = new ApprovingTransport() {

            @Override
            public String respond(
                String token,
                String model,
                String instructions,
                List<Map<String, Object>> turns,
                OpenAiTransport.Progress progress
            ) {
                assertEquals("access", token);
                assertEquals("chosen", model);
                input.set(List.copyOf(turns));
                calls.incrementAndGet();
                return "answer";
            }
        };
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var access = new AiAccess(directory, ROLE);
            var history = new ChatHistory(directory.resolve("history"));
            var first = event(USER, true, "1", "first");
            var done = new CountDownLatch(1);
            doAnswer(
                i -> {
                    done.countDown();
                    return null;
                }
            ).when(first.reply).queue(any(), any());
            try (var ai = new AiConversation(
                access,
                first.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                history,
                "guide"
            )) {
                new GvdListener(first.controls, ai).onMessageReceived(first.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
            var second = event("234567890123456789", true, "2", "second");
            var done2 = new CountDownLatch(1);
            doAnswer(
                i -> {
                    done2.countDown();
                    return null;
                }
            ).when(second.reply).queue(any(), any());
            try (var ai = new AiConversation(
                access,
                second.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                new GvdListener(second.controls, ai).onMessageReceived(second.messageEvent);
                assertTrue(done2.await(5, TimeUnit.SECONDS));
            }
            assertEquals(2, calls.get());
            assertEquals(
                List.of("first", "answer", "second"),
                input.get().stream().map(t -> t.get("content").toString().split("\\[発言本文\\]\\n", 2))
                        .map(parts -> parts[parts.length - 1]).toList()
            );
            assertEquals("2026-10-31 03:02:03 +09:00 JST", input.get().getFirst().get("timestamp_jst"));
            assertTrue(input.get().get(1).get("timestamp_jst").toString().endsWith("+09:00 JST"));
            assertEquals("2026-10-31 03:02:03 +09:00 JST", input.get().getLast().get("timestamp_jst"));
            verify(second.reply).mentionRepliedUser(false);
            verify(second.reply).setSuppressedNotifications(true);
            verify(second.reply).setAllowedMentions(argThat(Collection::isEmpty));
        }
    }

    @Test
    void unauthorizedMemberNeverReadsBodyOrCallsProvider() throws Exception {
        var transport = approvingTransport();
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, new OpenAiTransport(Duration.ofSeconds(3)), 0)) {
            var h = event(USER, false, "1", "private");
            clearInvocations(h.message);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                new GvdListener(h.controls, ai).onMessageReceived(h.messageEvent);
                verify(h.message, never()).getContentRaw();
                verifyNoInteractions(transport);
                verify(h.message, never()).reply(anyString());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = { "readme", "agents", "lib" })
    void missingServerDocumentNeverCallsModelOrSavesHistory(String channel) throws Exception {
        var transport = approvingTransport();
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var h = event(USER, true, "1", "question");
            when(h.guild.getTextChannelsByName(channel, false)).thenReturn(List.of());
            var done = new CountDownLatch(1);
            doAnswer(
                i -> {
                    done.countDown();
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
            verify(transport, never()).respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            );
            verify(h.message).reply(contains("#" + channel));
            assertFalse(java.nio.file.Files.exists(directory.resolve("history")));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { false, true })
    void mentionedChannelHistoryReachesModelWithoutPersistingRawTranscript(boolean withAttachment) throws Exception {
        var captured = new AtomicReference<List<Map<String, Object>>>();
        var transport = new ApprovingTransport() {

            @Override
            public String respond(
                String token,
                String model,
                String instructions,
                List<Map<String, Object>> turns,
                OpenAiTransport.Progress progress
            ) {
                captured.set(List.copyOf(turns));
                return "readback answer";
            }
        };
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            String content = "<#" + ChannelHistoryContextTest.ID + "> の内容readback";
            var h = event(USER, true, "post", content);
            if (withAttachment) {
                var image = AttachmentInputTest.attachment("photo.png", "image/png", new byte[] { 1, 2, 3 });
                when(h.message.getAttachments()).thenReturn(List.of(image));
            }
            var source = new ChannelHistoryContextTest();
            source.setup(ChannelHistoryContextTest.post("1", "source transcript", false));
            when(h.guild.getGuildChannelById(ChannelHistoryContextTest.ID)).thenReturn(source.channel);
            when(h.guild.getSelfMember()).thenReturn(source.bot);
            when(
                h.messageEvent.getMember().hasPermission(
                    source.channel,
                    net.dv8tion.jda.api.Permission.VIEW_CHANNEL,
                    net.dv8tion.jda.api.Permission.MESSAGE_HISTORY
                )
            ).thenReturn(true);
            var completed = new AtomicInteger();
            var done = new CountDownLatch(1);
            doAnswer(
                i -> {
                    i.<java.util.function.Consumer<Message>>getArgument(0).accept(h.message);
                    done.countDown();
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            var history = new ChatHistory(directory.resolve("history"));
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                history,
                "guide"
            )) {
                ai.onResponseCompleted(completed::incrementAndGet);
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
            assertTrue(captured.get().getLast().get("content").toString().contains("source transcript"));
            if (withAttachment) {
                assertTrue(
                    captured.get().getLast().get("content").toString().contains("data:image/png;base64,AQID")
                );
            }
            String key = ChannelControlsTest.CHANNEL +
                "-" +
                UUID.nameUUIDFromBytes("oaiapp_shared:owner".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Object persisted = history.load(key).turns.getFirst().get("content");
            assertFalse(persisted.toString().contains("source transcript"));
            if (withAttachment) {
                assertTrue(persisted.toString().contains("data:image/png;base64,AQID"));
            } else {
                assertTrue(persisted.toString().endsWith("[発言本文]\n" + content));
            }
            verify(h.message).reply("readback answer");
            assertEquals(1, completed.get());
        }
    }

    @Test
    void inaccessibleMentionStopsBeforeModelAndHistorySave() throws Exception {
        var transport = approvingTransport();
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            var h = event(USER, true, "1", "<#" + ChannelHistoryContextTest.ID + "> readback");
            var completed = new AtomicInteger();
            var done = new CountDownLatch(1);
            doAnswer(
                i -> {
                    i.<java.util.function.Consumer<Message>>getArgument(0).accept(h.message);
                    done.countDown();
                    return null;
                }
            ).when(h.reply).queue(any(), any());
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                ai.onResponseCompleted(completed::incrementAndGet);
                ai.accept(h.messageEvent);
                assertTrue(done.await(5, TimeUnit.SECONDS));
            }
            verify(transport, never()).respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            );
            verify(h.message).reply(contains("過去ログを取得できません"));
            assertEquals(0, completed.get());
            assertFalse(java.nio.file.Files.exists(directory.resolve("history")));
        }
    }

    @Test
    void completionCounterOnlyAdvancesAfterSuccessfulAiDelivery() throws Exception {
        var transport = new ApprovingTransport() {

            @Override
            public String respond(
                String token,
                String model,
                String instructions,
                List<Map<String, Object>> turns,
                OpenAiTransport.Progress progress
            ) {
                return "answer";
            }
        };
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            for (boolean success : new boolean[] { false, true }) {
                var h = event(USER, true, "post-" + success, "question");
                var completed = new AtomicInteger();
                var delivered = new CountDownLatch(1);
                doAnswer(
                    i -> {
                        if (success) {
                            i.<java.util.function.Consumer<Message>>getArgument(0).accept(h.message);
                        } else {
                            i.<java.util.function.Consumer<Throwable>>getArgument(1).accept(
                                new IllegalStateException()
                            );
                        }
                        delivered.countDown();
                        return null;
                    }
                ).when(h.reply).queue(any(), any());
                try (var ai = new AiConversation(
                    new AiAccess(directory, ROLE),
                    h.controls,
                    session,
                    transport,
                    new ResponseSettings(directory.resolve("response.properties")),
                    new ChatHistory(directory.resolve("history")),
                    "guide"
                )) {
                    ai.onResponseCompleted(completed::incrementAndGet);
                    ai.accept(h.messageEvent);
                    assertTrue(delivered.await(5, TimeUnit.SECONDS));
                    assertEquals(success ? 1 : 0, completed.get());
                }
            }
        }
    }

    @Test
    void completeImageWithDifferentMetadataSizeReachesAi() throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenReturn("answer");
        var h = event(USER, true, "1566086546992533535", "");
        var image = AttachmentInputTest.attachment("pc.jpg", "image/jpeg", new byte[242093]);
        when(image.getSize()).thenReturn(197778);
        when(h.message.getAttachments()).thenReturn(List.of(image));
        AttachmentHttpFixture.lengths.put(image.getUrl(), 242093L);
        var delivered = new CountDownLatch(1);
        doAnswer(
            i -> {
                delivered.countDown();
                return null;
            }
        ).when(h.reply).queue(any(), any());
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                String log = FailureDiagnosticsTest.capture(
                    () -> {
                        ai.accept(h.messageEvent);
                        try {
                            assertTrue(delivered.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                );
                assertTrue(log.contains("GVD_ATTACHMENT_SIZE_DIFFERENCE source_id=1566086546992533535"));
                assertFalse(log.contains("operation=ATTACHMENT"));
                verify(h.message).reply("answer");
                verify(transport)
                        .respond(
                            eq("access"),
                            eq("chosen"),
                            anyString(),
                            argThat(
                                turns -> {
                                    return turns.stream()
                                            .filter(turn -> "user".equals(turn.get("role")))
                                            .map(
                                                turn -> turn.get("content")
                                            )
                                            .filter(content -> content instanceof List<?>)
                                            .flatMap(
                                                content -> ((List<?>) content).stream()
                                            )
                                            .filter(part -> part instanceof Map<?, ?>)
                                            .map(
                                                part -> ((Map<?, ?>) part).get("image_url")
                                            )
                                            .filter(data -> data instanceof String)
                                            .anyMatch(
                                                data -> {
                                                    String value = (String) data;
                                                    return Base64.getDecoder().decode(
                                                        value.substring(value.indexOf(',') + 1)
                                                    ).length == 242093;
                                                }
                                            );
                                }
                            ),
                            any(OpenAiTransport.Progress.class)
                        );
            }
        }
    }

    @Test
    void attachmentFailureLogsSourceAndSizesBeforeReplyWithoutCallingAi() throws Exception {
        var transport = approvingTransport();
        var h = event(USER, true, "1566000639157473370", "");
        var image = AttachmentInputTest.attachment("private-photo.jpg", "image/jpeg", new byte[] { 1, 2, 3 });
        when(image.getSize()).thenReturn(4);
        AttachmentHttpFixture.lengths.put(image.getUrl(), 5L);
        when(h.message.getAttachments()).thenReturn(List.of(image));
        var delivered = new CountDownLatch(1);
        doAnswer(
            i -> {
                delivered.countDown();
                return null;
            }
        ).when(h.reply).queue(any(), any());
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            try (var ai = new AiConversation(
                new AiAccess(directory, ROLE),
                h.controls,
                session,
                transport,
                new ResponseSettings(directory.resolve("response.properties")),
                new ChatHistory(directory.resolve("history")),
                "guide"
            )) {
                String log = FailureDiagnosticsTest.capture(
                    () -> {
                        ai.accept(h.messageEvent);
                        try {
                            assertTrue(delivered.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                );
                assertTrue(log.contains("operation=ATTACHMENT source_id=1566000639157473370 reason=SIZE_MISMATCH"));
                assertTrue(log.contains("declared_bytes=4 actual_bytes=3"));
                assertFalse(log.contains("private-photo"));
                verify(h.message).reply(contains("添付ファイルを取得できません"));
                verifyNoInteractions(transport);
            }
        }
    }

    @Test
    void qaAttachmentOnlyPostReachesProviderAndDownloadFailureDoesNot() throws Exception {
        var transport = approvingTransport();
        when(
            transport.respond(
                anyString(),
                anyString(),
                anyString(),
                anyList(),
                any(OpenAiTransport.Progress.class)
            )
        ).thenReturn("answer");
        try (var accounts = new ChatGptAccounts(directory.resolve("auth"));
            var session = new ChatGptSession(accounts, transport, 0)) {
            account(accounts);
            for (boolean failed : new boolean[] { false, true }) {
                var h = event(USER, true, "attachment-" + failed, "");
                var image = AttachmentInputTest.attachment("a.png", "image/png", new byte[] { 1, 2, 3 });
                if (failed) {
                    when(image.getProxy().download()).thenReturn(
                        CompletableFuture.failedFuture(new java.io.IOException("private"))
                    );
                }
                when(h.message.getAttachments()).thenReturn(List.of(image));
                var done = new CountDownLatch(1);
                doAnswer(
                    i -> {
                        done.countDown();
                        return null;
                    }
                ).when(h.reply).queue(any(), any());
                try (var ai = new AiConversation(
                    new AiAccess(directory, ROLE),
                    h.controls,
                    session,
                    transport,
                    new ResponseSettings(directory.resolve("response.properties")),
                    new ChatHistory(directory.resolve("history")),
                    "guide"
                )) {
                    ai.accept(h.messageEvent);
                    assertTrue(done.await(5, TimeUnit.SECONDS));
                }
                if (failed) {
                    verify(h.message).reply(contains("添付ファイルを取得できません"));
                } else {
                    verify(h.message).reply("answer");
                }
            }
            verify(transport, times(1)).respond(
                eq("access"),
                eq("chosen"),
                anyString(),
                argThat(
                    turns -> ChatGptAccounts.JSON.valueToTree(turns).toString().contains(
                        "data:image/png;base64,AQID"
                    )
                ),
                any(OpenAiTransport.Progress.class)
            );
        }
    }
}
