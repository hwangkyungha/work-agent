package local.work;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatMarkdownTest {
    @Test void rendersSavedAssistantMarkdownWithoutChangingStoredTextOrUserMessages() {
        String markdown = """
                ## 이번 주 업무

                - **등록 시간** 확인
                - `CT-42` 검토

                | 업무 | 시간 |
                | --- | ---: |
                | 보고서 \\| 검토 | 2h |
                """;
        var assistant = Json.obj("role","assistant","text",markdown);
        var user = Json.obj("role","user","text","**원문 그대로**");
        var history = ChatMarkdown.history(List.of(user,assistant));

        assertSame(user,history.getFirst());
        assertFalse(user.has("renderedHtml"));
        assertFalse(assistant.has("renderedHtml"));
        assertEquals(markdown,history.getLast().path("text").asText());
        String html = Json.text(history.getLast(),"renderedHtml");
        for (String part : List.of("<h2>이번 주 업무</h2>","<ul>","<strong>등록 시간</strong>","<code>CT-42</code>",
                "<table>","<th>업무</th>","보고서 | 검토"))
            assertTrue(html.contains(part),part);
    }

    @Test void responseEscapesEmbeddedHtmlAndDropsUnsafeLinkTargets() {
        var reply = ChatMarkdown.reply(Json.obj("text","[위험](javascript:alert%281%29)\n\n<img src=x onerror=alert(1)>"));
        String html = Json.text(reply,"renderedHtml");
        assertFalse(html.contains("href=\"javascript:"));
        assertFalse(html.contains("<img "));
        assertTrue(html.contains("&lt;img"));
    }
}
