-- =====================================================================
-- CodeSentinel AI - one-off reset of Flyway V3 (indexing tables)
--
-- PURPOSE
--   Drop the three V3 tables (index_jobs, code_chunks, symbols) and the
--   V3 row in flyway_schema_history so Flyway re-applies the recreated
--   src/main/resources/db/migration/V3__indexing.sql on next startup.
--
-- THIS FILE IS NOT A FLYWAY MIGRATION. It lives outside db/migration on
-- purpose. Run it manually, once, in DBeaver against codesentinel_db.
--
-- HOW TO RUN (DBeaver)
--   0. STOP the Spring Boot application first (IndexingWorker touches
--      index_jobs).
--   1. Run STEP 1 queries (read-only) and eyeball the results.
--   2. Run STEP 2 (one DO block) with "Execute SQL Statement" (Ctrl+Enter)
--      with the cursor inside it, or select the whole block first.
--      It is a single statement => it is atomic on its own. Every safety
--      check is re-done inside it; if ANY check fails it RAISEs and
--      nothing at all is changed.
--   3. Run STEP 3 queries to confirm the post-reset state.
--
-- It never uses CASCADE and never touches users, repos, oauth_tokens or
-- the V1/V2 history rows.
-- =====================================================================


-- ---------------------------------------------------------------------
-- STEP 1 - read-only inspection
-- ---------------------------------------------------------------------

-- 1a. Flyway history (expect V1, V2, V3 all success = true, nothing newer)
SELECT installed_rank, version, script, checksum, success, installed_on
FROM public.flyway_schema_history
ORDER BY installed_rank;

-- 1b. Row counts of the three indexing tables (expect 0 / 0 / 0)
SELECT 'index_jobs' AS tbl, count(*) FROM public.index_jobs
UNION ALL
SELECT 'code_chunks', count(*) FROM public.code_chunks
UNION ALL
SELECT 'symbols', count(*) FROM public.symbols;

-- 1c. Objects OUTSIDE the three tables that depend on them (expect 0 rows)
WITH t AS (SELECT unnest(ARRAY['public.index_jobs'::regclass,
                               'public.code_chunks'::regclass,
                               'public.symbols'::regclass]) AS oid)
SELECT 'foreign key' AS kind, c.conname::text AS name, c.conrelid::regclass::text AS on_object
FROM pg_constraint c
WHERE c.contype = 'f'
  AND c.confrelid IN (SELECT oid FROM t)
  AND c.conrelid NOT IN (SELECT oid FROM t)
UNION ALL
SELECT DISTINCT 'view / rule', r.rulename::text, r.ev_class::regclass::text
FROM pg_depend d
JOIN pg_rewrite r ON r.oid = d.objid
WHERE d.classid = 'pg_rewrite'::regclass
  AND d.refobjid IN (SELECT oid FROM t)
  AND r.ev_class NOT IN (SELECT oid FROM t)
UNION ALL
SELECT DISTINCT 'column default using V3 sequence', ad.adrelid::regclass::text, s.seq::text
FROM (SELECT pg_get_serial_sequence(tbl, 'id')::regclass AS seq
      FROM unnest(ARRAY['public.index_jobs', 'public.code_chunks', 'public.symbols']) AS tbl) s
JOIN pg_depend d ON d.refobjid = s.seq AND d.classid = 'pg_attrdef'::regclass
JOIN pg_attrdef ad ON ad.oid = d.objid
WHERE ad.adrelid NOT IN (SELECT oid FROM t);


-- ---------------------------------------------------------------------
-- STEP 2 - guarded, atomic reset (single statement)
-- ---------------------------------------------------------------------
DO
$$
DECLARE
    v3_total    int;
    v3_ok       int;
    newer       int;
    n           bigint;
    deps        int;
    deleted     int;
BEGIN
    -- Fail fast instead of hanging if the app (or DBeaver tab) holds a lock.
    SET LOCAL lock_timeout = '5s';

    -- All three tables must exist.
    IF to_regclass('public.index_jobs') IS NULL
        OR to_regclass('public.code_chunks') IS NULL
        OR to_regclass('public.symbols') IS NULL THEN
        RAISE EXCEPTION 'ABORT: one of index_jobs / code_chunks / symbols does not exist';
    END IF;

    -- Lock them so nothing can insert between the emptiness check and DROP.
    LOCK TABLE public.index_jobs, public.code_chunks, public.symbols IN ACCESS EXCLUSIVE MODE;

    -- Check 1: V3 recorded exactly once, and that record succeeded.
    SELECT count(*),
           count(*) FILTER (WHERE success AND script = 'V3__indexing.sql')
    INTO v3_total, v3_ok
    FROM public.flyway_schema_history
    WHERE version = '3';

    IF v3_total <> 1 OR v3_ok <> 1 THEN
        RAISE EXCEPTION 'ABORT: expected exactly one successful V3__indexing.sql history row, found % row(s), % matching', v3_total, v3_ok;
    END IF;

    -- Check 2: no versioned migration other than 1, 2, 3 has been recorded.
    SELECT count(*) INTO newer
    FROM public.flyway_schema_history
    WHERE version IS NOT NULL
      AND version NOT IN ('1', '2', '3');

    IF newer <> 0 THEN
        RAISE EXCEPTION 'ABORT: % migration(s) other than V1/V2/V3 are recorded; resetting V3 is not safe', newer;
    END IF;

    -- Check 3: all three tables are empty.
    SELECT count(*) INTO n FROM public.index_jobs;
    IF n <> 0 THEN RAISE EXCEPTION 'ABORT: index_jobs has % row(s)', n; END IF;

    SELECT count(*) INTO n FROM public.code_chunks;
    IF n <> 0 THEN RAISE EXCEPTION 'ABORT: code_chunks has % row(s)', n; END IF;

    SELECT count(*) INTO n FROM public.symbols;
    IF n <> 0 THEN RAISE EXCEPTION 'ABORT: symbols has % row(s)', n; END IF;

    -- Check 4: no external FKs, views/rules or foreign column defaults depend on them.
    SELECT count(*) INTO deps
    FROM pg_constraint c
    WHERE c.contype = 'f'
      AND c.confrelid IN ('public.index_jobs'::regclass, 'public.code_chunks'::regclass, 'public.symbols'::regclass)
      AND c.conrelid NOT IN ('public.index_jobs'::regclass, 'public.code_chunks'::regclass, 'public.symbols'::regclass);
    IF deps <> 0 THEN RAISE EXCEPTION 'ABORT: % external foreign key(s) reference the V3 tables', deps; END IF;

    SELECT count(DISTINCT r.ev_class) INTO deps
    FROM pg_depend d
    JOIN pg_rewrite r ON r.oid = d.objid
    WHERE d.classid = 'pg_rewrite'::regclass
      AND d.refobjid IN ('public.index_jobs'::regclass, 'public.code_chunks'::regclass, 'public.symbols'::regclass)
      AND r.ev_class NOT IN ('public.index_jobs'::regclass, 'public.code_chunks'::regclass, 'public.symbols'::regclass);
    IF deps <> 0 THEN RAISE EXCEPTION 'ABORT: % view/rule dependency(ies) on the V3 tables', deps; END IF;

    SELECT count(*) INTO deps
    FROM (SELECT pg_get_serial_sequence(tbl, 'id')::regclass AS seq
          FROM unnest(ARRAY['public.index_jobs', 'public.code_chunks', 'public.symbols']) AS tbl) s
    JOIN pg_depend d ON d.refobjid = s.seq AND d.classid = 'pg_attrdef'::regclass
    JOIN pg_attrdef ad ON ad.oid = d.objid
    WHERE ad.adrelid NOT IN ('public.index_jobs'::regclass, 'public.code_chunks'::regclass, 'public.symbols'::regclass);
    IF deps <> 0 THEN RAISE EXCEPTION 'ABORT: % column default(s) elsewhere use a V3 sequence', deps; END IF;

    -- All checks passed: reset. No CASCADE - any unexpected dependency makes DROP fail and rolls back.
    DROP TABLE public.code_chunks;
    DROP TABLE public.symbols;
    DROP TABLE public.index_jobs;

    DELETE FROM public.flyway_schema_history
    WHERE version = '3'
      AND script = 'V3__indexing.sql'
      AND success = TRUE;
    GET DIAGNOSTICS deleted = ROW_COUNT;

    IF deleted <> 1 THEN
        RAISE EXCEPTION 'ABORT: expected to delete 1 V3 history row, deleted %', deleted;
    END IF;

    RAISE NOTICE 'V3 reset complete: 3 tables dropped, 1 history row deleted.';
END
$$;


-- ---------------------------------------------------------------------
-- STEP 3 - post-reset checks
-- ---------------------------------------------------------------------

-- 3a. History should now list only V1 and V2.
SELECT installed_rank, version, script, checksum, success
FROM public.flyway_schema_history
ORDER BY installed_rank;

-- 3b. All three should be NULL (tables gone). V1/V2 tables still present.
SELECT to_regclass('public.index_jobs')   AS index_jobs,
       to_regclass('public.code_chunks')  AS code_chunks,
       to_regclass('public.symbols')      AS symbols,
       to_regclass('public.users')        AS users,
       to_regclass('public.repos')        AS repos,
       to_regclass('public.oauth_tokens') AS oauth_tokens;
