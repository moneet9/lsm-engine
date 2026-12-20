#!/usr/bin/env bash
set -Eeuo pipefail

# Runs as root from systemd on EC2 boot. Uses only the EC2 instance role.
CONFIG_FILE="/etc/lsm-deploy.env"
if [[ ! -r "$CONFIG_FILE" ]]; then
  echo "Missing $CONFIG_FILE" >&2
  exit 1
fi
set -a
# shellcheck disable=SC1090
source "$CONFIG_FILE"
set +a

: "${AWS_REGION:?AWS_REGION is required}"
: "${CLOUDWATCH_REGION:?CLOUDWATCH_REGION is required}"
: "${S3_BUCKET:?S3_BUCKET is required}"
: "${AWS_ACCOUNT_ID:?AWS_ACCOUNT_ID is required}"

REGISTRY="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
ENGINE_REPOSITORY="lsm-engine"
FRONTEND_REPOSITORY="lsm-frontend"
ENGINE_IMAGE="${REGISTRY}/${ENGINE_REPOSITORY}"
FRONTEND_IMAGE="${REGISTRY}/${FRONTEND_REPOSITORY}"
NETWORK="lsm-network"
DATA_VOLUME="lsm-data"

echo "{\"event\":\"deployment_started\",\"region\":\"${AWS_REGION}\"}"

engine_json="$(aws ecr describe-images --region "$AWS_REGION" --repository-name "$ENGINE_REPOSITORY" --output json)"
frontend_json="$(aws ecr describe-images --region "$AWS_REGION" --repository-name "$FRONTEND_REPOSITORY" --output json)"

# Both repositories are immutable. Deploy the newest shared timestamp tag only,
# so a boot during a two-image upload cannot mix frontend/backend releases.
tag="$(python3 -c '
import json, re, sys
def releases(path):
    with open(path, encoding="utf-8") as f:
        details = json.load(f).get("imageDetails", [])
    result = set()
    for image in details:
        for tag in image.get("imageTags", []):
            if re.fullmatch(r"[0-9]{8}-[0-9]{6}(?:-b[0-9]{8})?", tag):
                result.add(tag)
    return result
shared = releases(sys.argv[1]) & releases(sys.argv[2])
print(max(shared) if shared else "")
' <(printf '%s' "$engine_json") <(printf '%s' "$frontend_json"))"

if [[ -z "$tag" ]]; then
  echo "{\"event\":\"deployment_skipped\",\"reason\":\"no_common_timestamp_tag\"}" >&2
  exit 1
fi

echo "{\"event\":\"deployment_release_selected\",\"tag\":\"$tag\"}"
aws ecr get-login-password --region "$AWS_REGION" |
  docker login --username AWS --password-stdin "$REGISTRY"
docker pull "${ENGINE_IMAGE}:$tag"
docker pull "${FRONTEND_IMAGE}:$tag"

docker network inspect "$NETWORK" >/dev/null 2>&1 || docker network create "$NETWORK" >/dev/null
docker volume inspect "$DATA_VOLUME" >/dev/null 2>&1 || docker volume create "$DATA_VOLUME" >/dev/null

docker rm -f lsm-frontend lsm-backend >/dev/null 2>&1 || true

docker run -d \
  --name lsm-backend \
  --restart unless-stopped \
  --network "$NETWORK" \
  --network-alias backend \
  --publish 127.0.0.1:8080:8080 \
  --volume "${DATA_VOLUME}:/data" \
  --env LSM_PORT=8080 \
  --env LSM_DATA_DIR=/data \
  --env LSM_BIND_ADDRESS=0.0.0.0 \
  --env "AWS_REGION=$AWS_REGION" \
  --env "S3_BUCKET=$S3_BUCKET" \
  --env S3_FORCE_PATH_STYLE=false \
  --log-driver awslogs \
  --log-opt "awslogs-region=$CLOUDWATCH_REGION" \
  --log-opt awslogs-group=/lsm-lab/backend \
  --log-opt awslogs-stream=ec2-backend \
  --log-opt awslogs-create-group=false \
  --log-opt mode=non-blocking \
  --log-opt max-buffer-size=4m \
  "${ENGINE_IMAGE}:$tag"

backend_ready=false
for attempt in $(seq 1 30); do
  if docker exec lsm-backend curl --fail --silent http://127.0.0.1:8080/health >/dev/null; then
    backend_ready=true
    break
  fi
  sleep 2
done
if [[ "$backend_ready" != true ]]; then
  docker logs --tail 100 lsm-backend >&2 || true
  echo "{\"event\":\"deployment_failed\",\"reason\":\"backend_health_check_failed\"}" >&2
  exit 1
fi

docker run -d \
  --name lsm-frontend \
  --restart unless-stopped \
  --network "$NETWORK" \
  --publish 80:80 \
  --log-driver awslogs \
  --log-opt "awslogs-region=$CLOUDWATCH_REGION" \
  --log-opt awslogs-group=/lsm-lab/frontend \
  --log-opt awslogs-stream=ec2-frontend \
  --log-opt awslogs-create-group=false \
  --log-opt mode=non-blocking \
  --log-opt max-buffer-size=1m \
  "${FRONTEND_IMAGE}:$tag"

sleep 2
if [[ "$(docker inspect --format '{{.State.Running}}' lsm-frontend)" != true ]]; then
  docker logs --tail 100 lsm-frontend >&2 || true
  echo "{\"event\":\"deployment_failed\",\"reason\":\"frontend_not_running\"}" >&2
  exit 1
fi

echo "{\"event\":\"deployment_completed\",\"tag\":\"$tag\",\"backend_image\":\"${ENGINE_IMAGE}:$tag\",\"frontend_image\":\"${FRONTEND_IMAGE}:$tag\"}"
docker ps --filter name=lsm-backend --filter name=lsm-frontend
