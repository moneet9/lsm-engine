#!/usr/bin/env bash
set -Eeuo pipefail

# Runs in CodeBuild from the checked-out repository root. CodeBuild's service
# role supplies AWS credentials; no access keys are stored in the repository.
AWS_REGION="ap-southeast-2"
AWS_ACCOUNT_ID="355381435898"
DEPLOY_SCRIPT_BUCKET="lsmscript"
REGISTRY="${AWS_ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com"
ENGINE_IMAGE="${REGISTRY}/lsm-engine"
FRONTEND_IMAGE="${REGISTRY}/lsm-frontend"

: "${CODEBUILD_BUILD_NUMBER:?This script must run in CodeBuild}"

# The build number keeps tags unique even if multiple builds start in one second.
IMAGE_TAG="$(date -u +%Y%m%d-%H%M%S)-b$(printf '%08d' "$CODEBUILD_BUILD_NUMBER")"

echo "Building release ${IMAGE_TAG}"
ECR_PASSWORD="$(aws ecr get-login-password --region "$AWS_REGION")"
printf '%s' "$ECR_PASSWORD" |
  docker login --username AWS --password-stdin "$REGISTRY"
unset ECR_PASSWORD

docker build --platform linux/amd64 \
  -f "lsm engine/Dockerfile" \
  -t "${ENGINE_IMAGE}:${IMAGE_TAG}" \
  "lsm engine"
docker build --platform linux/amd64 \
  -f "frontend/Dockerfile" \
  -t "${FRONTEND_IMAGE}:${IMAGE_TAG}" \
  "frontend"

# Push both images before updating S3. EC2 only deploys a tag shared by both repos.
docker push "${ENGINE_IMAGE}:${IMAGE_TAG}"
docker push "${FRONTEND_IMAGE}:${IMAGE_TAG}"

# Publish the boot script from the same commit as the images.
aws s3 cp deploy/aws/boot-deploy.sh \
  "s3://${DEPLOY_SCRIPT_BUCKET}/deploy/boot-deploy.sh" \
  --region "$AWS_REGION"

echo "Published both images and boot script for ${IMAGE_TAG}"
