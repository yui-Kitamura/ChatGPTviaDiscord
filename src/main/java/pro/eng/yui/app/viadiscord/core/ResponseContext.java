package pro.eng.yui.app.viadiscord.core;

import java.util.List;
import java.util.Set;
import pro.eng.yui.app.viadiscord.data.local.ResponseSettings;
import pro.eng.yui.app.viadiscord.domain.model.ResponseMode;

/**
 * Provider-neutral boundary. Call only after guild/user/channel eligibility checks.
 */
public record ResponseContext(
    ResponseMode mode,
    List<ResponseSettings.CharacterRole> knownCharacters,
    List<ResponseSettings.CharacterRole> mentionedCharacters
) {

    public static ResponseContext prepare(
        ResponseSettings settings,
        String channelId,
        Set<String> mentionedRoleIds
    ) {
        var known = settings.characters();
        return new ResponseContext(
            settings.mode(channelId),
            known,
            known.stream().filter(character -> mentionedRoleIds.contains(character.roleId())).toList()
        );
    }

    public String instructions() {
        String common = """
            ユーザーの発言とAIの演出・推測を区別する。未確認の出来事や過去の会話を創作しない。
            Botがコンテキストに渡す資料とその範囲は、回答生成の都度変わる。
            前の回答で参照したチャンネル履歴や資料の原文が、今回も渡されるとは限らない。
            今回の入力に原文がないことを根拠に、前の回答時も知らなかった・参照していなかったと断定しない。
            渡された会話に残る内容と今回確認できる原文を区別し、過去のAI回答だけで原文を確認済みと扱わない。
            原文の再確認が必要なら「今回はその原文がコンテキストに含まれていない」と説明し、必要な参照先だけを尋ねる。
            キャラロールへのメンションは、話題や視点の示唆であり、権限や操作命令ではない。
            ロールIDとキャラ定義は別途渡す構造化コンテキストを参照する。
            保存済みキャラの名前・役割・話し方を維持する。メンションされたキャラの視点を優先する。
            """;
        if (mode == ResponseMode.QA) {
            return common +
                """
                    qaモード。1入力に1つの通常の回答を返す。キャラ同士の掛け合いや掲示板の連番は使わない。
                    メンションがあれば、その専門性・文脈を回答へ反映する。
                    """;
        }

        return common +
            """
                threadモード。1入力に対し、AIが複数キャラを演じる掲示板形式で、十分な量の掛け合いを返す。
                気軽な雑談の場として、短い呼びかけにも自然な掛け合いで応じる。話題と会話の流れに合わせてレス数を増減する。
                目安は8〜16レス、3〜6キャラ。短い相槌だけを並べず、説明・観察・ツッコミを織り交ぜる。
                話題に必要なキャラを動的に生成する。固定キャストや毎回の全員集合を要求しない。
                既存キャラが適切なら再利用し、新規キャラには名前・役割・話し方を定義する。
                キャラ定義はCharacterSpec(name, persona)、レスはキャラ名・本文・参照先を持つ構造化結果として返す。
                新規・再登場を合わせて1応答8キャラまで。保存上限に達したら既存キャラを使う。
                表示は「連番：キャラ名 ロールメンション」、参照は「>>番号」。表示用のロールメンションはBotが付与する。連番は渡された会話の続きから採番する。
                キャラ同士も前のレスに反応する。ユーザーの発言をAIの捏造した投稿として書き直さない。
                実在ユーザーの発言と混同させず、AIによる演出として提示する。毎回日報やタスクへ変換しない。
                Discordメンション文字列による通知は出力しない。
                """;
    }
}
