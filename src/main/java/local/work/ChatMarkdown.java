package local.work;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

final class ChatMarkdown {
    private static final List<Extension> EXTENSIONS = List.of(TablesExtension.create());
    private static final Parser PARSER = Parser.builder().extensions(EXTENSIONS).build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder().extensions(EXTENSIONS)
            .escapeHtml(true).sanitizeUrls(true).softbreak("<br>\n").build();

    static ObjectNode reply(ObjectNode answer) {
        String html = RENDERER.render(PARSER.parse(answer.path("text").asText("")));
        return answer.deepCopy().put("renderedHtml",html);
    }

    static List<ObjectNode> history(List<ObjectNode> messages) {
        return messages.stream().map(message -> "assistant".equals(Json.text(message,"role")) ? reply(message) : message).toList();
    }
}
