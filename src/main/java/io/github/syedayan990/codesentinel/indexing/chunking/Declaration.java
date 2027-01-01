package io.github.syedayan990.codesentinel.indexing.chunking;

import java.util.List;

/**
 * A class, type or function found by a structure scanner. Lines are 1-based and inclusive: {@code startLine} is the
 * first attached comment or decorator line, {@code line} the line of the declaration itself (where a symbol
 * look-up should point), {@code headerEndLine} the line that opens the body.
 *
 * @param kind        {@code METHOD} for functions and methods; {@code CLASS}, {@code INTERFACE}, {@code ENUM},
 *                    {@code STRUCT}, {@code TYPE} or {@code NAMESPACE} for types
 * @param parentName  the qualified name of the enclosing type (for a Go method, its receiver type; for a JavaScript
 *                    member assignment, the object), or null
 * @param signature   the declaration header on one line
 * @param annotations decorator lines, as written
 * @param aliases     other qualified names the same function is assigned to ({@code req.get = req.header =
 *                    function ...}): symbols of their own, but no second chunk of the same lines
 */
public record Declaration(String name, String kind, String parentName, int line, int startLine, int headerEndLine,
                          int endLine, String signature, List<String> annotations, List<String> aliases) {

    public Declaration(String name, String kind, String parentName, int line, int startLine, int headerEndLine,
                       int endLine, String signature, List<String> annotations) {
        this(name, kind, parentName, line, startLine, headerEndLine, endLine, signature, annotations, List.of());
    }

    public Declaration {
        aliases = List.copyOf(aliases);
    }

    public boolean isType() {
        return !"METHOD".equals(kind);
    }

    public String qualifiedName() {
        return parentName == null ? name : parentName + "." + name;
    }

    Declaration withAliases(List<String> names) {
        return new Declaration(name, kind, parentName, line, startLine, headerEndLine, endLine, signature,
                annotations, names);
    }
}
