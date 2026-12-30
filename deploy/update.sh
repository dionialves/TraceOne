#!/usr/bin/env bash
# Atualização de produção; não remove volumes nem recria o PostgreSQL.
set -Eeuo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
compose=(docker compose -f compose.yaml -f compose.prod.yaml)
health_timeout="${APP_HEALTH_TIMEOUT:-600}"

log() { printf '\n[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"; }
fail() { printf '\nERRO: %s\n' "$*" >&2; exit 1; }

[[ "$health_timeout" =~ ^[1-9][0-9]*$ ]] || fail "APP_HEALTH_TIMEOUT deve ser um inteiro positivo."
command -v git >/dev/null || fail "Git não encontrado."
command -v docker >/dev/null || fail "Docker não encontrado."
command -v flock >/dev/null || fail "flock não encontrado (util-linux)."
docker compose version >/dev/null
docker info >/dev/null
[[ -f .env ]] || fail "Arquivo .env não encontrado."

# Impede dois deploys simultâneos neste checkout; não bloqueia o Git.
exec 9>"$(git rev-parse --git-path routiva-update.lock)"
flock -n 9 || fail "Já existe uma atualização em execução."

[[ "$(git branch --show-current)" == main ]] || fail "A atualização exige a branch main."
git diff --quiet && git diff --cached --quiet || fail "Existem alterações locais em arquivos versionados."
old_commit="$(git rev-parse HEAD)"

log "1/7 - Atualizando código (checkout anterior: $old_commit)"
git pull --ff-only origin main
[[ "$(git rev-parse HEAD)" == "$(git rev-parse origin/main)" ]] || fail "HEAD não corresponde a origin/main."
new_commit="$(git rev-parse HEAD)"
git diff --quiet "$old_commit" "$new_commit" -- deploy/update.sh ||
    fail "O script mudou durante o pull. Execute bash deploy/update.sh novamente."
export TRACEONE_SHA="$new_commit"
"${compose[@]}" config --quiet
log "Versão selecionada: $new_commit"

log "2/7 - Verificando PostgreSQL e migrações anteriores"
# Nunca criar/recriar um banco no deploy. Se o serviço existir e estiver parado,
# start inicia exatamente o contêiner existente, com seus volumes.
[[ -n "$("${compose[@]}" ps -a -q postgres)" ]] || fail "Contêiner postgres inexistente; confira o projeto Compose e o volume de produção."
if [[ -z "$("${compose[@]}" ps -q postgres)" ]]; then
    "${compose[@]}" start postgres
fi
deadline=$((SECONDS + 60))
until "${compose[@]}" exec -T postgres sh -c 'pg_isready -U "$POSTGRES_USER" -d "$POSTGRES_DB"' >/dev/null 2>&1; do
    (( SECONDS < deadline )) || fail "PostgreSQL não ficou pronto em 60 segundos."
    sleep 2
done

# Evita atualizar por cima de uma migração interrompida que deixou uma cópia
# possivelmente desatualizada dos minutos. A decisão sobre essa cópia é manual.
"${compose[@]}" exec -T postgres sh -c 'psql -X -q -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
BEGIN READ ONLY;
SET LOCAL statement_timeout = '10s';
DO $$
BEGIN
    IF to_regclass('ping_aggregation_progress') IS NULL THEN
        RAISE EXCEPTION 'Banco de produção não reconhecido: ping_aggregation_progress ausente';
    END IF;
    IF to_regclass('ping_sample') IS NULL
        OR NOT EXISTS (SELECT 1 FROM ping_aggregation_progress WHERE id = 1) THEN
        RAISE EXCEPTION 'Banco de produção não reconhecido: amostras ou cursor de agregação ausentes';
    END IF;
    IF to_regclass('ping_minute') IS NULL AND to_regclass('ping_aggregate') IS NULL THEN
        RAISE EXCEPTION 'Histórico de agregação não encontrado';
    END IF;
    IF to_regclass('ping_aggregate') IS NOT NULL THEN
        IF NOT EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = current_schema
              AND table_name = 'ping_aggregation_progress'
              AND column_name = 'rollup_format'
        ) THEN
            RAISE EXCEPTION 'ping_aggregate existente sem formato conhecido; verifique a migração antiga antes do deploy';
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM ping_aggregation_progress WHERE id = 1 AND rollup_format = 3
        ) THEN
            RAISE EXCEPTION 'ping_aggregate existente sem transição concluída para o formato 3; verifique a migração antiga antes do deploy';
        END IF;
    END IF;
END $$;
COMMIT;
SQL

log "3/7 - Baixando imagens do GHCR (os contêineres atuais permanecem em execução)"
"${compose[@]}" pull --policy always app collector tftp

log "4/7 - Atualizando coletor e TFTP, sem recriar o PostgreSQL"
"${compose[@]}" up -d --no-deps --no-build --pull never --wait --wait-timeout 180 collector tftp

log "5/7 - Atualizando aplicação para $new_commit"
# A versão anterior não registra correções em indicator_late. Encerre-a
# explicitamente antes de iniciar a migração do esquema pela nova aplicação.
# O coletor continua em execução, com sua fila persistente.
if [[ -n "$("${compose[@]}" ps -a -q app)" ]]; then
    "${compose[@]}" stop app
fi
"${compose[@]}" up -d --no-deps --no-build --pull never app

# O healthcheck do Docker pode marcar o app como unhealthy durante um startup
# demorado. Consultamos diretamente o Actuator por até o prazo configurado.
deadline=$((SECONDS + health_timeout))
until "${compose[@]}" exec -T app curl --fail --silent --max-time 5 http://127.0.0.1:8080/actuator/health >/dev/null 2>&1; do
    if (( SECONDS >= deadline )); then
        "${compose[@]}" ps
        "${compose[@]}" logs --tail=100 app
        fail "A aplicação não ficou saudável em ${health_timeout}s. A limpeza do Docker não foi executada."
    fi
    sleep 5
done
"${compose[@]}" exec -T collector routiva-collector --health >/dev/null
"${compose[@]}" exec -T postgres sh -c 'pg_isready -U "$POSTGRES_USER" -d "$POSTGRES_DB"' >/dev/null

log "6/7 - Validando esquema e progresso dos indicadores"
# schema.sql cria/migra as tabelas no startup; não executar DDL ou reiniciar
# cursores aqui. A verificação lê apenas metadados e registros singleton,
# sem varrer agregados ou aguardar a reconstrução histórica em segundo plano.
"${compose[@]}" exec -T postgres sh -c 'psql -X -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' <<'SQL'
BEGIN READ ONLY;
SET LOCAL statement_timeout = '10s';
DO $$
DECLARE
    relation_name TEXT;
BEGIN
    FOREACH relation_name IN ARRAY ARRAY[
        'ping_aggregate', 'ping_aggregate_history', 'ping_aggregation_progress',
        'ping_history_promotion', 'ping_history_retention', 'ping_raw_target',
        'ping_aggregation_execution', 'ping_aggregation_execution_stage', 'ping_cleanup_execution',
        'indicator_service', 'indicator_window', 'indicator_late', 'ping_trend',
        'availability_indicator', 'indicator_endpoint', 'indicator_execution'
    ] LOOP
        IF to_regclass(relation_name) IS NULL THEN
            RAISE EXCEPTION 'Esquema incompleto: % ausente', relation_name;
        END IF;
    END LOOP;
    IF NOT EXISTS (SELECT 1 FROM indicator_service WHERE id = 1) THEN
        RAISE EXCEPTION 'Configuração e cursor dos indicadores ausentes';
    END IF;
END $$;
SELECT rollup_format, rollups_ready, raw_cursor_id,
       to_timestamp(NULLIF(complete_through, 0) / 1000.0) AS agregado_ate
FROM ping_aggregation_progress WHERE id = 1;
SELECT through_id, reference_at FROM ping_raw_target WHERE id = 1;
SELECT destination_minutes, source_rows, effective_batch, retries, reference_at, cursor_at, through_at
FROM ping_aggregation_execution ORDER BY id DESC LIMIT 1;
SELECT enabled, batch_size, pause_ms, timeout_seconds, revision, live_revision, batch_id,
       to_timestamp(NULLIF(loaded_from, 0) / 1000.0) AS historico_desde,
       to_timestamp(NULLIF(through_at, 0) / 1000.0) AS indicadores_ate
FROM indicator_service WHERE id = 1;
COMMIT;
SQL
log "Esquema validado. A carga dos indicadores continua em segundo plano conforme a configuração."
log "Acompanhe em Configuração → Serviços → Indicadores de disponibilidade."

log "7/7 - Aplicação saudável e esquema validado. Limpando recursos Docker não utilizados (todos os volumes preservados)"
# Remoção global: contêineres parados, redes sem uso, imagens não usadas
# e cache de build. Não usar --volumes nem down -v.
docker system prune -a -f

log "Atualização concluída no commit $new_commit"
"${compose[@]}" ps
docker system df
