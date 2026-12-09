#!/usr/bin/env bash
# Public HTTPS tunnels for the conformance jobs.
#
#   start <cloudflared> <origin> <log_file> <pid_file> <label>   prints the public https URL
#   stop <pid_file>                                              stops cloudflared, deletes the tunnel and its DNS record
#   cleanup [max_age_hours]                                      deletes CI tunnels and DNS records older than max_age_hours
#
# With CLOUDFLARE_API_TOKEN, CLOUDFLARE_ACCOUNT_ID, CLOUDFLARE_ZONE_ID and CLOUDFLARE_TUNNEL_DOMAIN set, start
# creates a named tunnel on our own Cloudflare account, at ci-<run>-<attempt>-<label>.<domain>.
# Without them (forks, or before the account is configured), or when the named tunnel cannot be created,
# it falls back to a trycloudflare.com quick tunnel.
#
# Free plan limits worth knowing: 200 DNS records per zone (5 per conformance run), 1,200 API calls per
# 5 minutes, one subdomain level for the universal certificate, 100 MB uploads, 125 s origin response timeout.
set -euo pipefail

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
api=https://api.cloudflare.com/client/v4
name_prefix=ci-
record_comment=waltid-ci-tunnel

log() { printf '%s\n' "$*" >&2; }

named_tunnels_configured() {
  [[ -n ${CLOUDFLARE_API_TOKEN:-} && -n ${CLOUDFLARE_ACCOUNT_ID:-} && -n ${CLOUDFLARE_ZONE_ID:-} && -n ${CLOUDFLARE_TUNNEL_DOMAIN:-} ]]
}

# cf <method> <path> [json-body] prints the API "result". POST is not retried, so a lost response
# cannot create a duplicate; idempotent methods retry on 429 and 5xx.
cf() {
  local method=$1 path=$2 body=${3:-} response
  local args=(--silent --show-error --connect-timeout 10 --max-time 60 -X "$method"
    -H "Authorization: Bearer ${CLOUDFLARE_API_TOKEN}" -H 'Content-Type: application/json')
  [[ $method == POST ]] || args+=(--retry 4 --retry-delay 3 --retry-all-errors)
  [[ -z $body ]] || args+=(--data "$body")
  response=$(curl "${args[@]}" "$api$path") || { log "Cloudflare API $method $path failed."; return 1; }
  if ! jq -e '.success == true' >/dev/null 2>&1 <<<"$response"; then
    log "Cloudflare API $method $path returned: $(jq -c '.errors // .' 2>/dev/null <<<"$response" || printf '%s' "$response")"
    return 1
  fi
  jq -c '.result' <<<"$response"
}

state_file_for() { printf '%s.cloudflare' "$1"; }

hostname_for() {
  local label
  label=$(printf '%s-%s-%s' "${GITHUB_RUN_ID:-local$$}" "${GITHUB_RUN_ATTEMPT:-1}" "$1" | tr '[:upper:]' '[:lower:]' | tr -c 'a-z0-9-\n' '-')
  label="${name_prefix}${label}"
  printf '%s' "${label:0:63}" | sed 's/-*$//'
}

start_named() {
  local cloudflared=$1 origin=$2 log_file=$3 pid_file=$4 label=$5
  local host state tunnel_id dns_id token pid code
  host=$(hostname_for "$label")
  state=$(state_file_for "$pid_file")
  : >"$state"

  tunnel_id=$(cf POST "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel" \
    "$(jq -nc --arg name "$host" '{name: $name, config_src: "cloudflare"}')" | jq -r '.id') || return 1
  printf 'TUNNEL_ID=%s\n' "$tunnel_id" >>"$state"

  cf PUT "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel/${tunnel_id}/configurations" \
    "$(jq -nc --arg host "${host}.${CLOUDFLARE_TUNNEL_DOMAIN}" --arg origin "$origin" \
      '{config: {ingress: [{hostname: $host, service: $origin}, {service: "http_status:404"}]}}')" >/dev/null || return 1

  dns_id=$(cf POST "/zones/${CLOUDFLARE_ZONE_ID}/dns_records" \
    "$(jq -nc --arg name "${host}.${CLOUDFLARE_TUNNEL_DOMAIN}" --arg content "${tunnel_id}.cfargotunnel.com" \
      --arg comment "${record_comment} ${GITHUB_REPOSITORY:-local}/${GITHUB_RUN_ID:-local}" \
      '{type: "CNAME", name: $name, content: $content, proxied: true, ttl: 1, comment: $comment}')" | jq -r '.id') || return 1
  printf 'DNS_ID=%s\n' "$dns_id" >>"$state"

  token=$(cf GET "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel/${tunnel_id}/token" | jq -r '.') || return 1
  [[ -n ${GITHUB_ACTIONS:-} ]] && printf '::add-mask::%s\n' "$token" >&2

  TUNNEL_TOKEN=$token "$cloudflared" tunnel --no-autoupdate run </dev/null >"$log_file" 2>&1 &
  pid=$!
  printf '%s\n' "$pid" >"$pid_file"

  local elapsed
  for ((elapsed = 0; elapsed < 60; elapsed++)); do
    kill -0 "$pid" 2>/dev/null || { log 'cloudflared exited before connecting.'; cat "$log_file" >&2; return 1; }
    grep -q 'Registered tunnel connection' "$log_file" && break
    sleep 1
  done
  ((elapsed < 60)) || { log 'cloudflared did not register a connection within 60s.'; cat "$log_file" >&2; return 1; }

  # 530 means Cloudflare cannot reach the tunnel yet. Any other answer (502 included, as the origin
  # may only start later in the job) means the edge routes this hostname to us.
  for ((elapsed = 0; elapsed < 24; elapsed++)); do
    code=$(curl --silent --output /dev/null --write-out '%{http_code}' --connect-timeout 5 --max-time 10 \
      "https://${host}.${CLOUDFLARE_TUNNEL_DOMAIN}/" || true)
    [[ $code != 000 && $code != 530 ]] && break
    sleep 5
  done
  ((elapsed < 24)) || { log "https://${host}.${CLOUDFLARE_TUNNEL_DOMAIN} did not route to the tunnel (last status ${code})."; return 1; }

  printf 'https://%s.%s\n' "$host" "$CLOUDFLARE_TUNNEL_DOMAIN"
}

stop() {
  local pid_file=$1 state pid TUNNEL_ID='' DNS_ID='' attempt
  if [[ -f $pid_file ]]; then
    pid=$(<"$pid_file")
    if [[ $pid =~ ^[1-9][0-9]*$ ]]; then
      kill "$pid" 2>/dev/null || true
      for ((attempt = 0; attempt < 10; attempt++)); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
      kill -KILL "$pid" 2>/dev/null || true
    fi
    rm -f "$pid_file"
  fi

  state=$(state_file_for "$pid_file")
  [[ -f $state ]] || return 0
  # shellcheck disable=SC1090
  source "$state"
  if [[ -n $DNS_ID ]]; then
    cf DELETE "/zones/${CLOUDFLARE_ZONE_ID}/dns_records/${DNS_ID}" >/dev/null || log "::warning::Could not delete DNS record ${DNS_ID}; the scheduled cleanup will remove it."
  fi
  if [[ -n $TUNNEL_ID ]]; then
    cf DELETE "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel/${TUNNEL_ID}/connections" >/dev/null 2>&1 || true
    for ((attempt = 1; attempt <= 5; attempt++)); do
      cf DELETE "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel/${TUNNEL_ID}" >/dev/null && break
      ((attempt < 5)) && sleep 3
    done
    ((attempt <= 5)) || log "::warning::Could not delete tunnel ${TUNNEL_ID}; the scheduled cleanup will remove it."
  fi
  rm -f "$state"
}

start() {
  local cloudflared=$1 origin=$2 log_file=$3 pid_file=$4 label=$5
  if named_tunnels_configured; then
    if start_named "$cloudflared" "$origin" "$log_file" "$pid_file" "$label"; then
      return 0
    fi
    log '::warning::Named Cloudflare tunnel failed; falling back to a quick tunnel.'
    stop "$pid_file" || true
  else
    log 'Cloudflare account not configured for this run; using a quick tunnel.'
  fi
  bash "$script_dir/start-quick-tunnel.sh" "$cloudflared" "$origin" "$log_file" "$pid_file"
}

# Lists every page of a collection endpoint as one JSON array.
cf_list() {
  local path=$1 page=1 items='[]' result
  while :; do
    result=$(cf GET "${path}$([[ $path == *\?* ]] && echo '&' || echo '?')per_page=100&page=${page}") || return 1
    [[ $(jq 'length' <<<"$result") -gt 0 ]] || break
    items=$(jq -c --argjson more "$result" '. + $more' <<<"$items")
    page=$((page + 1))
  done
  printf '%s' "$items"
}

cleanup() {
  local max_age_hours=${1:-8} cutoff tunnels records id failed=0
  named_tunnels_configured || { log 'Cloudflare account not configured; nothing to clean up.'; return 0; }
  cutoff=$(($(date +%s) - max_age_hours * 3600))
  # Cloudflare timestamps carry fractional seconds, which fromdateiso8601 rejects.
  local older='(sub("\\.[0-9]+"; "") | fromdateiso8601) < $cutoff'

  records=$(cf_list "/zones/${CLOUDFLARE_ZONE_ID}/dns_records?type=CNAME") || return 1
  for id in $(jq -r --arg prefix "$name_prefix" --arg comment "$record_comment" --argjson cutoff "$cutoff" \
    ".[] | select((.name | startswith(\$prefix)) and ((.comment // \"\") | startswith(\$comment)) and (.created_on | $older)) | .id" <<<"$records"); do
    log "Deleting stale DNS record $id"
    cf DELETE "/zones/${CLOUDFLARE_ZONE_ID}/dns_records/${id}" >/dev/null || failed=1
  done

  tunnels=$(cf_list "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel?is_deleted=false") || return 1
  for id in $(jq -r --arg prefix "$name_prefix" --argjson cutoff "$cutoff" \
    ".[] | select((.name | startswith(\$prefix)) and (.created_at | $older)) | .id" <<<"$tunnels"); do
    log "Deleting stale tunnel $id"
    cf DELETE "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel/${id}/connections" >/dev/null 2>&1 || true
    cf DELETE "/accounts/${CLOUDFLARE_ACCOUNT_ID}/cfd_tunnel/${id}" >/dev/null || failed=1
  done
  return "$failed"
}

command=${1:-}
shift || true
case "$command" in
  start) (($# == 5)) || { log "usage: $0 start <cloudflared> <origin> <log_file> <pid_file> <label>"; exit 2; }; start "$@" ;;
  stop) (($# == 1)) || { log "usage: $0 stop <pid_file>"; exit 2; }; stop "$@" || true ;;
  cleanup) cleanup "$@" ;;
  *) log "usage: $0 start|stop|cleanup ..."; exit 2 ;;
esac
