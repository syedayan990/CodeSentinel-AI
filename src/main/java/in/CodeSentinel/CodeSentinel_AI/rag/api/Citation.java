
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Collectors;

public record Citation(
        int id,
        String filePath,
        int startLine,
        int endLine,
        String symbol,
        String url
) {

    public static Citation of(
            int id,
            String repoFullName,
            String commitSha,
            String filePath,
            int startLine,
            int endLine,
            String symbol
    ) {
        String encodedPath = Arrays.stream(filePath.split("/", -1))
                .map(segment -> URLEncoder.encode(
                        segment,
                        StandardCharsets.UTF_8
                ).replace("+", "%20"))
                .collect(Collectors.joining("/"));

        String url = "https://github.com/"
                + repoFullName
                + "/blob/"
                + commitSha
                + "/"
                + encodedPath
                + "#L" + startLine
                + "-L" + endLine;

        return new Citation(
                id,
                filePath,
                startLine,
                endLine,
                symbol,
                url
        );
    }
}
