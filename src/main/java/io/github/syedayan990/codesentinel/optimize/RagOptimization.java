package io.github.syedayan990.codesentinel.optimize;

import io.github.syedayan990.codesentinel.rag.TechnologyCheck;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The cost / latency collaborators of the RAG pipeline, handed to {@code RagService} as one object. {@link #disabled()} is
 * what RagService uses when built without them (tests, the isolated eval context): every feature off, exactly the
 * plain RAG pipeline. There is no budget collaborator here: the daily token budget is unchanged
 * ({@code DailyTokenLedger} / {@code BudgetAdvisor}).
 */
@Component
public class RagOptimization {

    private final OptimizationProperties props;
    private final AnswerCache cache;
    private final SymbolIndexTool symbols;
    private final ModelRouter router;
    private final ParallelRetrieval parallel;

    private final TechnologyCheck technology;

    /** Without the technology check. */
    public RagOptimization(OptimizationProperties props, AnswerCache cache, SymbolIndexTool symbols,
                           ModelRouter router, ParallelRetrieval parallel) {
        this(props, cache, symbols, router, parallel, null);
    }

    @Autowired
    public RagOptimization(OptimizationProperties props, AnswerCache cache, SymbolIndexTool symbols,
                           ModelRouter router, ParallelRetrieval parallel, TechnologyCheck technology) {
        this.props = props;
        this.cache = cache;
        this.symbols = symbols;
        this.router = router;
        this.parallel = parallel;
        this.technology = technology;
    }

    /** Everything off. */
    public static RagOptimization disabled() {
        OptimizationProperties off = OptimizationProperties.disabled();
        return new RagOptimization(off, null, null, new ModelRouter(off), null);
    }

    public OptimizationProperties props() {
        return props;
    }

    public boolean exactCacheOn() {
        return cache != null && props.exactCacheOn();
    }

    public boolean semanticCacheOn() {
        return cache != null && props.semanticCacheOn();
    }

    public AnswerCache cache() {
        return cache;
    }

    public boolean symbolIndexOn() {
        return symbols != null && props.symbolIndexOn();
    }

    public SymbolIndexTool symbols() {
        return symbols;
    }

    /** Shares the symbol index's switch: both answer from the index alone, without a model call. */
    public boolean technologyCheckOn() {
        return technology != null && props.symbolIndexOn();
    }

    public TechnologyCheck technology() {
        return technology;
    }

    public ModelRouter router() {
        return router;
    }

    public boolean parallelRetrievalOn() {
        return parallel != null && props.parallelRetrievalOn();
    }

    public ParallelRetrieval parallel() {
        return parallel;
    }
}
