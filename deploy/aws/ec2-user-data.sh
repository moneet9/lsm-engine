#!/bin/bash
set -Eeuo pipefail

# Amazon Linux 2023 EC2 user data. Runs at first launch and installs a
# systemd service that downloads the current deploy script from S3 on each boot.
dnf install -y docker python3 awscli-2
systemctl enable --now docker

install -d -m 0755 /opt/lsm-deploy
cat >/etc/lsm-deploy.env <<'ENV'
AWS_ACCOUNT_ID=355381435898
AWS_REGION=ap-southeast-2
CLOUDWATCH_REGION=ap-southeast-2
S3_BUCKET=lsm-mp-data-4
DEPLOY_SCRIPT_BUCKET=lsmscript
ENV
chmod 0600 /etc/lsm-deploy.env

cat >/usr/local/sbin/lsm-deploy-launcher <<'LAUNCHER'
#!/usr/bin/env bash
set -Eeuo pipefail
set -a
source /etc/lsm-deploy.env
set +a

script=/run/lsm-boot-deploy.sh
for attempt in $(seq 1 10); do
  if aws s3 cp "s3://${DEPLOY_SCRIPT_BUCKET}/deploy/boot-deploy.sh" "$script" --region "$AWS_REGION"; then
    chmod 0700 "$script"
    exec /bin/bash "$script"
  fi
  echo "Could not download deployment script (attempt $attempt/10)." >&2
  sleep 6
done
exit 1
LAUNCHER
chmod 0750 /usr/local/sbin/lsm-deploy-launcher

cat >/etc/systemd/system/lsm-deploy.service <<'UNIT'
[Unit]
Description=Deploy the newest shared LSM frontend and backend images from ECR
Wants=network-online.target
After=network-online.target docker.service
Requires=docker.service

[Service]
Type=oneshot
ExecStart=/usr/local/sbin/lsm-deploy-launcher
TimeoutStartSec=15min
Restart=on-failure
RestartSec=60

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
systemctl enable lsm-deploy.service
systemctl start lsm-deploy.service
