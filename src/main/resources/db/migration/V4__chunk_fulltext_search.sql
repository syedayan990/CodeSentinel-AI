
CREATE OR REPLACE FUNCTION public.codesentinel_code_search_text(
    symbol_name TEXT,
    file_path TEXT,
    content TEXT
)
RETURNS TEXT
LANGUAGE SQL
IMMUTABLE
PARALLEL SAFE
AS $function$
SELECT pg_catalog.regexp_replace(
               pg_catalog.regexp_replace(
                       COALESCE(symbol_name, '') || ' ' ||
                       COALESCE(file_path, '') || ' ' ||
                       COALESCE(content, ''),
                       '([a-z0-9])([A-Z])',
                       pg_catalog.chr(92) || '1 ' || pg_catalog.chr(92) || '2',
                       'g'
               ),
               '[_./]',
               ' ',
               'g'
       );
$function$;

ALTER TABLE public.code_chunks
    ADD COLUMN search_tsv tsvector
        GENERATED ALWAYS AS (
            pg_catalog.to_tsvector(
                    'pg_catalog.simple'::regconfig,
                    public.codesentinel_code_search_text(
                            symbol_name,
                            file_path,
                            content
                    )
            )
            ) STORED;

CREATE INDEX idx_code_chunks_search_tsv
    ON public.code_chunks
    USING GIN (search_tsv);
