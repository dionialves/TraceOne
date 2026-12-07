-- PostgreSQL. Executar após a migração e a conferência do histórico e do painel do AP.
BEGIN;

DO $cleanup$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = to_regclass('radio_collection')
            AND attname = 'execution_id' AND NOT attisdropped
    ) THEN
        RAISE EXCEPTION 'A nova radio_collection ainda não existe. Execute a migração primeiro.';
    END IF;

    IF to_regclass('radio_collection_legacy') IS NULL THEN
        IF to_regclass('radio_visit') IS NOT NULL OR to_regclass('radio_observation') IS NOT NULL
            OR to_regclass('radio_latency') IS NOT NULL OR to_regclass('radio_mac_binding') IS NOT NULL THEN
            RAISE EXCEPTION 'Tabelas legadas encontradas sem a tabela de coletas original.';
        END IF;
        RETURN;
    END IF;

    LOCK TABLE radio_visit, radio_observation, radio_collection_legacy, radio_latency, radio_mac_binding IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE radio_collection IN SHARE MODE;

    IF EXISTS (
        SELECT 1 FROM radio_collection_legacy old
        WHERE NOT EXISTS (SELECT 1 FROM radio_collection new WHERE new.id = old.id)
    ) OR EXISTS (
        SELECT 1 FROM (
            SELECT DISTINCT ON (visit_id, client_id, mac) id, visit_id, client_id, mac
            FROM radio_observation ORDER BY visit_id, client_id, mac, measured_at DESC, id DESC
        ) o
        WHERE NOT EXISTS (
            SELECT 1 FROM radio_collection_legacy c
            WHERE c.visit_id = o.visit_id AND c.client_id = o.client_id AND c.mac = o.mac
        ) AND NOT EXISTS (
            SELECT 1 FROM radio_collection new WHERE new.id = md5('raw:' || o.id)
        )
    ) THEN
        RAISE EXCEPTION 'Histórico rádio incompleto. Execute a migração antes de remover as tabelas antigas.';
    END IF;
    DROP TABLE radio_latency, radio_collection_legacy, radio_observation,
        radio_visit, radio_mac_binding, radio_identity_lock;
END;
$cleanup$;
COMMIT;
