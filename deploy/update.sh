#!/usr/bin/env bash
# Gerenciador de versões de produção; não altera o esquema nem os volumes.
set -Eeuo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
root="$PWD"
health_timeout="${APP_HEALTH_TIMEOUT:-600}"
services=(app collector tftp)

log() { printf '\n[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"; }
fail() { printf '\nERRO: %s\n' "$*" >&2; exit 1; }
usage() {
    cat <<'HELP'
Uso:
  bash deploy/update.sh              Atualiza para origin/main
  bash deploy/update.sh <SHA ou tag>  Instala uma versão publicada no GHCR
  bash deploy/update.sh rollback      Retorna à versão anterior
  bash deploy/update.sh --help

Pré-requisitos: backup PostgreSQL atualizado e verificado, login no GHCR.
O rollback troca as imagens e a configuração Compose, não restaura o banco.
HELP
}
is_sha() { [[ "$1" =~ ^[0-9a-f]{40}$ ]]; }

(( $# <= 1 )) || { usage >&2; exit 1; }
requested="${1:-}"
case "$requested" in
    --help|-h) usage; exit 0 ;;
    rollback|--rollback) mode=rollback ;;
    "") mode=latest ;;
    -*) usage >&2; exit 1 ;;
    *) mode=version ;;
esac

[[ "$health_timeout" =~ ^[1-9][0-9]*$ ]] || fail "APP_HEALTH_TIMEOUT deve ser um inteiro positivo."
for command in git docker flock; do
    command -v "$command" >/dev/null || fail "$command não encontrado."
done
docker compose version >/dev/null
docker info >/dev/null
[[ -f .env ]] || fail "Arquivo .env não encontrado."

# Estado independente do checkout, persistido após cada etapa do deploy.
git_dir="$(git rev-parse --absolute-git-dir)"
state="$git_dir/traceone-deploy.state"
exec 9>"$git_dir/routiva-update.lock"
flock -n 9 || fail "Já existe uma atualização em execução."

current=-
previous=-
pending=-
save_state() {
    local temporary
    temporary="$(mktemp "$git_dir/traceone-deploy.XXXXXX")"
    printf '%s\n' "$current" "$previous" "$pending" > "$temporary"
    mv -f -- "$temporary" "$state"
}

# O checkout administra todas as versões. Inclusive no rollback, não trocamos
# de branch nem substituímos este script por uma versão antiga.
base=(docker compose --project-directory "$root" -f "$root/compose.yaml")
if [[ -f "$state" ]]; then
    {
        IFS= read -r current && IFS= read -r previous && IFS= read -r pending &&
            ! IFS= read -r extra
    } < "$state" || fail "Estado do deploy inválido: $state"
    for version in "$current" "$previous" "$pending"; do
        [[ "$version" == - ]] || is_sha "$version" || fail "SHA inválido no estado do deploy."
    done
else
    # Na primeira execução, descobre a versão instalada, não o HEAD do Git.
    app_id="$("${base[@]}" ps -a -q app)"
    if [[ -n "$app_id" ]]; then
        image="$(docker inspect --format '{{.Config.Image}}' "$app_id")"
        if [[ "$image" =~ ^ghcr\.io/dionialves/traceone-app:([0-9a-f]{40})$ ]]; then
            current="${BASH_REMATCH[1]}"
        fi
    fi
fi

case "$mode" in
    latest)
        git fetch origin main
        ref=origin/main
        ;;
    version)
        git fetch origin main --tags
        ref="$requested"
        ;;
    rollback)
        if [[ "$pending" != - ]]; then
            ref="$current"
        else
            ref="$previous"
        fi
        [[ "$ref" != - ]] || fail "Nenhuma versão anterior registrada. Informe o SHA desejado explicitamente."
        log "Rollback de aplicação: o PostgreSQL não será restaurado. A versão deve ser compatível com o banco atual."
        ;;
esac
if ! target="$(git rev-parse --verify --end-of-options "$ref^{commit}" 2>/dev/null)"; then
    # Um SHA detectado de uma instalação anterior pode ainda não estar no clone.
    if [[ "$mode" == rollback ]]; then
        git fetch origin main
        target="$(git rev-parse --verify --end-of-options "$ref^{commit}")"
    else
        fail "Versão não encontrada: $ref"
    fi
fi
is_sha "$target" || fail "SHA de destino inválido."
export TRACEONE_SHA="$target"

# Usa os manifests da versão selecionada, mas mantém os caminhos relativos,
# .env e o nome do projeto Compose da instalação original.
manifests="$(mktemp -d)"
trap 'rm -rf -- "$manifests"' EXIT
git show "$target:compose.yaml" > "$manifests/compose.yaml"
git show "$target:compose.prod.yaml" > "$manifests/compose.prod.yaml"
compose=(docker compose --project-directory "$root" -f "$manifests/compose.yaml" -f "$manifests/compose.prod.yaml")
"${compose[@]}" config --quiet

log "1/4 - Versão selecionada: $target (instalada: $current)"
# Verificação apenas operacional: não cria um banco nem consulta tabelas.
[[ -n "$("${compose[@]}" ps -a -q postgres)" ]] || fail "Contêiner postgres inexistente; confira o projeto Compose de produção."
if [[ -z "$("${compose[@]}" ps -q postgres)" ]]; then
    "${compose[@]}" start postgres
fi
deadline=$((SECONDS + 60))
until "${compose[@]}" exec -T postgres sh -c 'pg_isready -U "$POSTGRES_USER" -d "$POSTGRES_DB"' >/dev/null 2>&1; do
    (( SECONDS < deadline )) || fail "PostgreSQL não ficou pronto em 60 segundos."
    sleep 2
done

log "2/4 - Obtendo imagens da versão (sem build local)"
# SHA imutável: mantém e reutiliza imagens locais, inclusive para rollback.
"${compose[@]}" pull --policy missing "${services[@]}"

# Registra a tentativa antes de substituir qualquer serviço. Em uma falha,
# rollback retorna à última versão instalada, não à tentativa incompleta.
pending="$target"
save_state

log "3/4 - Atualizando serviços"
if [[ -n "$("${compose[@]}" ps -a -q app)" ]]; then
    "${compose[@]}" stop app
fi
"${compose[@]}" up -d --no-deps --no-build --pull never --wait --wait-timeout 180 collector tftp
"${compose[@]}" up -d --no-deps --no-build --pull never app

log "4/4 - Aguardando saúde dos serviços"
deadline=$((SECONDS + health_timeout))
until
    ready=true
    for service in "${services[@]}"; do
        id="$("${compose[@]}" ps -a -q "$service")"
        if [[ -z "$id" ]]; then
            ready=false
            continue
        fi
        status="$(docker inspect --format '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$id")"
        case "$status" in
            'running healthy'|'running none') ;;
            *) ready=false ;;
        esac
    done
    "$ready"
do
    if (( SECONDS >= deadline )); then
        "${compose[@]}" ps || true
        "${compose[@]}" logs --tail=100 "${services[@]}" || true
        fail "Serviços não ficaram saudáveis em ${health_timeout}s. Use rollback ou repita a atualização após corrigir a causa."
    fi
    sleep 5
done

if [[ "$current" != "$target" ]]; then
    previous="$current"
fi
current="$target"
pending=-
save_state

log "Versão instalada: $current | anterior: $previous"
"${compose[@]}" ps
