-- PostgreSQL. Execute antes de subir a versão que usa a nova radio_collection.
BEGIN;

DO $migration$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = to_regclass('radio_collection')
            AND attname = 'visit_id' AND NOT attisdropped
    ) THEN
        ALTER TABLE radio_collection RENAME TO radio_collection_legacy;
    END IF;

    ALTER TABLE radio_client ADD COLUMN IF NOT EXISTS future_login VARCHAR(255);

    CREATE TABLE IF NOT EXISTS radio_collection (
        id VARCHAR(36) PRIMARY KEY,
        execution_id VARCHAR(36) NOT NULL,
        client_id VARCHAR(36) NOT NULL REFERENCES radio_client(id) ON DELETE CASCADE,
        host_id VARCHAR(255) NOT NULL,
        mac VARCHAR(17) NOT NULL,
        observed_from BIGINT NOT NULL,
        observed_to BIGINT NOT NULL,
        data TEXT NOT NULL,
        tested_at BIGINT,
        icmp_data TEXT,
        UNIQUE(execution_id, host_id, mac)
    );
    CREATE INDEX IF NOT EXISTS idx_radio_collection_client_observed
        ON radio_collection(client_id, observed_to DESC, id DESC);
    CREATE INDEX IF NOT EXISTS idx_radio_collection_host_observed
        ON radio_collection(host_id, observed_to DESC);

    -- Permite reexecução após a remoção das tabelas legadas.
    IF to_regclass('radio_collection_legacy') IS NULL THEN
        IF to_regclass('radio_visit') IS NOT NULL OR to_regclass('radio_observation') IS NOT NULL
            OR to_regclass('radio_latency') IS NOT NULL OR to_regclass('radio_mac_binding') IS NOT NULL THEN
            RAISE EXCEPTION 'Tabelas legadas encontradas sem a tabela de coletas original.';
        END IF;
        RETURN;
    END IF;

    LOCK TABLE radio_visit, radio_observation, radio_collection_legacy, radio_latency, radio_mac_binding IN SHARE MODE;
    LOCK TABLE radio_client, radio_collection IN SHARE ROW EXCLUSIVE MODE;

    -- O ID antigo identifica a linha migrada, inclusive quando o mesmo MAC, durante
    -- uma visita, teve coletas pertencentes a clientes diferentes.
    INSERT INTO radio_collection (
        id, execution_id, client_id, host_id, mac, observed_from, observed_to, data, tested_at, icmp_data
    )
    SELECT c.id, c.id, c.client_id, c.host_id, c.mac, c.observed_from, c.observed_to,
        (jsonb_strip_nulls(jsonb_build_object(
            'apName', v.host_name,
            'radio-name', src.raw ->> 'radio-name',
            'signalSeverity', substring(src.raw ->> 'signal-severity' from '^[0-3]$')::integer,
            'connectionSeverity', substring(src.raw ->> 'quality-severity' from '^[0-3]$')::integer,
            'connectionDiagnosis', CASE WHEN src.raw IS NOT NULL THEN jsonb_build_object(
                'severity', substring(src.raw ->> 'quality-severity' from '^[0-3]$')::integer,
                'label', src.raw ->> 'quality', 'reason', src.raw ->> 'quality-primary-reason',
                'summary', src.raw ->> 'quality-summary', 'at', src.measured_at) END
        )) || c.data::jsonb)::text, ping.tested_at, ping.data
    FROM radio_collection_legacy c JOIN radio_visit v ON v.id = c.visit_id
    LEFT JOIN LATERAL (
        SELECT o.raw_data::jsonb AS raw, o.measured_at
        FROM radio_observation o
        WHERE o.visit_id = c.visit_id AND o.client_id = c.client_id AND o.mac = c.mac
            AND o.measured_at <= c.observed_to
        ORDER BY o.measured_at DESC, o.id DESC LIMIT 1
    ) src ON true
    LEFT JOIN LATERAL (
        SELECT l.tested_at, l.data
        FROM radio_latency l
        WHERE l.visit_id = c.visit_id AND l.mac = c.mac
            AND (jsonb_typeof(l.data::jsonb -> 'observationAt') IS DISTINCT FROM 'number'
                 OR (l.data::jsonb ->> 'observationAt')::numeric BETWEEN c.observed_from AND c.observed_to)
        ORDER BY l.tested_at DESC LIMIT 1
    ) ping ON true
    ON CONFLICT (id) DO NOTHING;

    -- Preserva a identificação e o período de grupos que nunca tiveram resumo.
    WITH missing AS (
        SELECT o.*, v.host_id, v.host_name,
            MIN(o.measured_at) OVER sample_group AS first_at,
            COUNT(*) OVER sample_group AS sample_count,
            ROW_NUMBER() OVER (sample_group ORDER BY o.measured_at DESC, o.id DESC) AS rn
        FROM radio_observation o JOIN radio_visit v ON v.id = o.visit_id
        WHERE NOT EXISTS (
            SELECT 1 FROM radio_collection_legacy c
            WHERE c.visit_id = o.visit_id AND c.client_id = o.client_id AND c.mac = o.mac
        )
        WINDOW sample_group AS (PARTITION BY o.visit_id, o.client_id, o.mac)
    )
    INSERT INTO radio_collection (
        id, execution_id, client_id, host_id, mac, observed_from, observed_to, data, tested_at, icmp_data
    )
    SELECT migration_id.id, migration_id.id, m.client_id, m.host_id, m.mac, m.first_at, m.measured_at,
        (raw.data || jsonb_build_object(
            'apName', m.host_name, 'sampleCount', m.sample_count, 'observedLogin', m.observed_login,
            'incomplete', true, 'radio-name', raw.data ->> 'radio-name',
            'interface', raw.data ->> 'interface', 'ip-address', raw.data ->> 'ip-address',
            'uptime', raw.data ->> 'uptime',
            'signalSeverity', substring(raw.data ->> 'signal-severity' from '^[0-3]$')::integer,
            'connectionSeverity', substring(raw.data ->> 'quality-severity' from '^[0-3]$')::integer,
            'connectionDiagnosis', jsonb_build_object(
                'severity', substring(raw.data ->> 'quality-severity' from '^[0-3]$')::integer,
                'label', raw.data ->> 'quality', 'reason', raw.data ->> 'quality-primary-reason',
                'summary', raw.data ->> 'quality-summary', 'at', m.measured_at)
        ))::text, ping.tested_at, ping.data
    FROM missing m
    CROSS JOIN LATERAL (SELECT md5('raw:' || m.id) AS id) migration_id
    CROSS JOIN LATERAL (SELECT m.raw_data::jsonb AS data) raw
    LEFT JOIN LATERAL (
        SELECT l.tested_at, l.data FROM radio_latency l
        WHERE l.visit_id = m.visit_id AND l.mac = m.mac
            AND (jsonb_typeof(l.data::jsonb -> 'observationAt') IS DISTINCT FROM 'number'
                 OR (l.data::jsonb ->> 'observationAt')::numeric BETWEEN m.first_at AND m.measured_at)
        ORDER BY l.tested_at DESC LIMIT 1
    ) ping ON true
    WHERE m.rn = 1
    ON CONFLICT (id) DO NOTHING;

    -- Mantém o último retrato do AP quando ele só existia nas observações antigas.
    WITH latest AS (
        SELECT DISTINCT ON (v.host_id) v.host_id, o.visit_id, o.measured_at
        FROM radio_visit v JOIN radio_observation o ON o.visit_id = v.id
        ORDER BY v.host_id, o.measured_at DESC, o.visit_id DESC
    ), snapshots AS (
        SELECT l.host_id, l.measured_at, count(*) AS clients,
            jsonb_agg(o.raw_data::jsonb ||
                jsonb_strip_nulls(jsonb_build_object('mac-address', o.mac, 'recorded-login', COALESCE(c.login, o.observed_login)))
                ORDER BY o.mac) AS rows
        FROM latest l JOIN radio_observation o ON o.visit_id = l.visit_id AND o.measured_at = l.measured_at
        JOIN radio_client c ON c.id = o.client_id
        GROUP BY l.host_id, l.measured_at
    )
    UPDATE access_point a
    SET wireless_rows = s.rows::text, wireless_measured_at = s.measured_at, connected_clients = s.clients
    FROM snapshots s
    WHERE a.host_id = s.host_id AND (a.wireless_measured_at IS NULL OR a.wireless_measured_at < s.measured_at);

    -- Mantém a preferência manual vigente como valor para futuras coletas.
    INSERT INTO radio_client (id, provisional_mac, future_login, created_at)
    SELECT DISTINCT ON (b.mac) md5('manual:' || b.mac), b.mac, c.login, b.recorded_at
    FROM radio_mac_binding b JOIN radio_client c ON c.id = b.client_id
    WHERE b.origin = 'MANUAL' AND b.valid_to IS NULL AND c.login IS NOT NULL
    ORDER BY b.mac, b.valid_from DESC, b.recorded_at DESC, b.id DESC
    ON CONFLICT (provisional_mac) DO UPDATE SET future_login = EXCLUDED.future_login
    WHERE radio_client.future_login IS NULL;
END;
$migration$;

COMMIT;
