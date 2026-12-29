#!/usr/bin/env bash
# Atualização de produção; não remove volumes nem recria o PostgreSQL.
set -Eeuo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
compose=(docker compose -f compose.yaml)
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
old_commit="$(git rev-parse --short HEAD)"

log "1/6 - Atualizando código (versão anterior: $old_commit)"
git pull --ff-only origin main
[[ "$(git rev-parse HEAD)" == "$(git rev-parse origin/main)" ]] || fail "HEAD não corresponde a origin/main."
new_commit="$(git rev-parse --short HEAD)"
"${compose[@]}" config --quiet
log "Versão selecionada: $new_commit"

log "2/6 - Verificando PostgreSQL e migrações anteriores"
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

log "3/6 - Construindo imagens (os contêineres atuais permanecem em execução)"
"${compose[@]}" build app collector tftp

log "4/6 - Atualizando coletor e TFTP, sem recriar o PostgreSQL"
"${compose[@]}" up -d --no-deps --no-build --wait --wait-timeout 180 collector tftp

log "5/6 - Atualizando aplicação para $new_commit"
"${compose[@]}" up -d --no-deps --no-build app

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

log "6/6 - Aplicação saudável. Limpando recursos Docker não utilizados (todos os volumes preservados)"
# Remoção global: contêineres parados, redes sem uso, imagens não usadas
# e cache de build. Não usar --volumes nem down -v.
docker system prune -a -f

log "Atualização concluída: $old_commit -> $new_commit"
"${compose[@]}" ps
docker system df
