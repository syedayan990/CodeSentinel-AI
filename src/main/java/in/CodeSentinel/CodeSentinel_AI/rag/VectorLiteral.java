
package in.CodeSentinel.CodeSentinel_AI.rag;

final class VectorLiteral {

    private VectorLiteral() {
    }

    static String of(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 10).append('[');

        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }

        return sb.append(']').toString();
    }
}
