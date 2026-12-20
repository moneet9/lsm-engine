# AWS Deployment Notes

This document records the AWS setup described so far for the LSM project. It separates resources the owner reported creating from steps that still need to be checked or completed.

## Account and region

- AWS account ID shown in the ECR console: `355381435898`.
- AWS billing and plan status are managed in the AWS console; verify current charges and quotas there before deploying resources.
- The project region selected in the console is `ap-southeast-2` (Sydney). Use this region consistently for ECR, EC2, and the S3 bucket. Confirm the bucket's actual region in S3 before configuring the application.
- The account experience indicated that region selection is managed. IAM Identity Providers showed a feature-unavailable message requiring advanced features. GitHub OIDC setup was therefore not pursued.

## Resources reported as created

### S3

- Bucket: `lsm-mp-data-4`.
- Verify its region and contents in the S3 console before using it from EC2.
- Local MinIO can use `S3_ENDPOINT=http://localhost:9000` and path-style addressing. For AWS S3, leave `S3_ENDPOINT` unset, set the bucket and region, and use virtual-hosted S3 addressing.
- The backend now uploads flushed Java SSTables under `lsm-java/sstables/<table-name>`, publishes `lsm-java/MANIFEST` after table changes. At startup, a missing local Java manifest and SSTables are restored from S3 in full. Point lookups then use the local SSTable cache.
- The WAL and working files remain on the EC2 Docker volume. Keep that volume persistent: unflushed WAL records are not mirrored to S3, so replacing the EC2 instance can lose writes since the last SSTable flush.
- When no explicit AWS keys are set, the container uses the AWS SDK default credential chain and obtains temporary credentials from the EC2 instance role. Do not put MinIO demo credentials on EC2.
- The native Windows launcher intentionally uses local files only; use the Linux ECR container on EC2 to exercise the AWS S3 client and S3 object storage path.

### Amazon ECR

Two private repositories were created in `ap-southeast-2`:

| Repository | URI |
| --- | --- |
| `lsm-engine` | `355381435898.dkr.ecr.ap-southeast-2.amazonaws.com/lsm-engine` |
| `lsm-frontend` | `355381435898.dkr.ecr.ap-southeast-2.amazonaws.com/lsm-frontend` |

The console showed immutable image tags and AES-256 encryption. Since tags are immutable, publish each build with a new tag (for example, a timestamp or Git commit ID); don't try to overwrite an existing tag such as `latest`.

### EC2 instance role

The role intended for the EC2 host was reported to have these permissions:

- `AmazonEC2ContainerRegistryReadOnly` — lets EC2 pull images from ECR.
- `AmazonSSMManagedInstanceCore` — supports Systems Manager access, subject to the instance and SSM setup being complete.
- An inline S3 policy named `LsmBucketAccess` — reported as added, but the screenshot showed `Attached entities: 0`. Verify the policy is actually present on the EC2 instance role and grants only the required access to `lsm-mp-data-4`.
- Required S3 actions are `s3:GetObject`, `s3:PutObject`, and `s3:DeleteObject` on `arn:aws:s3:::lsm-mp-data-4/lsm-java/MANIFEST` and `arn:aws:s3:::lsm-mp-data-4/lsm-java/sstables/*`. The engine does not currently need bucket listing permission.
- If the container cannot obtain role credentials, enable IMDSv2 and set the EC2 metadata response hop limit to 2 so the Docker bridge container can receive the metadata response.

The ECR read-only policy is for the EC2 host to **pull** images. A separate identity used by the local VS Code terminal needs ECR push permissions to **publish** images.

## Logging configuration prepared in the repository

`docker-compose.aws.yml` is a standalone EC2 deployment file. It runs the ECR images supplied in `BACKEND_IMAGE` and `FRONTEND_IMAGE`, attaches a persistent Docker volume for `/data`, and configures Docker's `awslogs` driver for these CloudWatch Logs groups:

- `/lsm-lab/backend`
- `/lsm-lab/frontend`

The compose file defaults `CLOUDWATCH_REGION` to `ap-southeast-2` to match ECR and the reported project region, and sets `awslogs-create-group` to `false`. Create both groups in that region before starting the stack, or set `CLOUDWATCH_REGION` to the region where you created them. The EC2 role needs `logs:CreateLogStream`, `logs:PutLogEvents`, and `logs:DescribeLogStreams` on those groups. The groups and permissions have not yet been confirmed as created.

The project also has `docker-compose.yml` for local containers. Its backend port is bound to `127.0.0.1:8080`, while its frontend publishes port `80`. Use `docker-compose.aws.yml` on EC2; it does not try to build from source on the instance.

## Local configuration and credentials

The checked-in `.env.example` contains local MinIO demo defaults (`moneet` / `moneet123`), a local MinIO endpoint, and small LSM tuning values. These are **not AWS credentials**. Do not use them as AWS access keys, put real AWS keys in source control, or copy the localhost endpoint into the EC2 deployment environment.

Use AWS CLI sign-in or another approved local AWS credential profile for the manual push. Do not put credentials in Docker images, this document, or the Git repository. The AWS CLI ECR login token is short-lived.

## Manual image publishing from VS Code

The repository supports both manual image publishing and an optional CodeBuild publishing pipeline. The manual workflow builds the frontend and Java 21 engine locally, then pushes both images directly to ECR. The CodeBuild workflow is defined in `buildspec.yml` and `deploy/aws/codebuild-build-and-publish.sh`.

Prerequisites:

1. Docker Desktop is running and AWS CLI v2 is installed.
2. The terminal is signed into the AWS account and can access ECR in `ap-southeast-2`.
3. The local AWS identity has ECR push permissions for the two repositories. The EC2 role's read-only ECR policy is not enough for pushing.

PowerShell commands from the repository root (use a fresh tag for every push):

```powershell
aws sts get-caller-identity

$region = "ap-southeast-2"
$engine = "355381435898.dkr.ecr.ap-southeast-2.amazonaws.com/lsm-engine"
$frontend = "355381435898.dkr.ecr.ap-southeast-2.amazonaws.com/lsm-frontend"
$tag = Get-Date -Format "yyyyMMdd-HHmmss"

aws ecr get-login-password --region $region |
  docker login --username AWS --password-stdin "355381435898.dkr.ecr.ap-southeast-2.amazonaws.com"

docker build --platform linux/amd64 -f ".\lsm engine\Dockerfile" -t "${engine}:${tag}" ".\lsm engine"
docker push "${engine}:${tag}"

docker build --platform linux/amd64 -f ".\frontend\Dockerfile" -t "${frontend}:${tag}" ".\frontend"
docker push "${frontend}:${tag}"
```

After each push, confirm the new tag appears in the matching ECR repository. The `linux/amd64` target is appropriate for an x86-64 EC2 instance; match it to the instance architecture if a different instance type is selected.

## Optional: CodeCommit-triggered builds

Repository files are prepared for a CodePipeline source stage connected to CodeCommit and a CodeBuild action. `buildspec.yml` runs `deploy/aws/codebuild-build-and-publish.sh`, which builds both images in CodeBuild, pushes them to ECR using one unique shared tag, and uploads the boot script to `s3://lsmscript/deploy/boot-deploy.sh`. No local Docker login or AWS keys in the repository are needed. Set the CodeBuild artifact type to **No artifacts**: the build publishes images to ECR and the deployment script to S3, so it does not need to produce a pipeline file artifact.

When configuring CodeBuild, use a Linux managed image with Docker support, enable privileged mode, set the service role to allow ECR image push and `s3:PutObject` on the boot-script object, and enable CloudWatch build logs. The policy template is `deploy/aws/codebuild-publish-policy.json`; the CodeBuild role also needs the normal CloudWatch Logs permissions. CodePipeline needs permission to read the chosen CodeCommit repository and start the CodeBuild project.

After a CodeCommit push, wait for CodePipeline and CodeBuild to succeed, then run `sudo systemctl restart lsm-deploy.service` on EC2. The existing EC2 script accepts the timestamp/build-number tag format produced by CodeBuild and deploys the newest tag shared by both ECR repositories. Configure CodePipeline with automatic source-change detection. This pipeline is not yet created in AWS.

On EC2, after copying `docker-compose.aws.yml` to the instance and creating both CloudWatch log groups, set the image references to the exact immutable tags you pushed, then pull and start the stack:

```bash
export AWS_REGION=ap-southeast-2
export CLOUDWATCH_REGION=ap-southeast-2
export S3_BUCKET=lsm-mp-data-4
export BACKEND_IMAGE=355381435898.dkr.ecr.ap-southeast-2.amazonaws.com/lsm-engine:<tag>
export FRONTEND_IMAGE=355381435898.dkr.ecr.ap-southeast-2.amazonaws.com/lsm-frontend:<tag>

docker compose -f docker-compose.aws.yml pull
docker compose -f docker-compose.aws.yml up -d
docker compose -f docker-compose.aws.yml ps
docker compose -f docker-compose.aws.yml logs --tail 100 backend
```

The backend startup log includes `"s3_enabled":true` when the bucket setting is active. Backend HTTP requests are emitted as JSON lines to stdout/stderr and are sent by the Docker logging driver to CloudWatch.

## Optional: deploy automatically when EC2 boots

The files in `deploy/aws/` add a manual-push, automatic-start flow. You still build and push both images from VS Code. The EC2 boot service selects the newest timestamp tag present in **both** ECR repositories, then runs those images. It uses Docker directly, so the instance does not need the Docker Compose plugin. Keep `lsm-mp-data-4` dedicated to application data; use a separate bucket for the deployment script.

### Publish the boot script to S3

The separate deployment bucket is `lsmscript` in `ap-southeast-2`. Keep Block Public Access enabled. Upload the script from the project root:

```powershell
aws s3 cp ./deploy/aws/boot-deploy.sh s3://lsmscript/deploy/boot-deploy.sh --region ap-southeast-2
```

The local AWS CLI identity needs permission to upload that object. The EC2 role needs `s3:GetObject` for `arn:aws:s3:::lsmscript/deploy/boot-deploy.sh`. The engine separately reads and writes `lsm-java/MANIFEST` and `lsm-java/sstables/*` only in the application data bucket, `lsm-mp-data-4`.

The least-privilege policy file is `deploy/aws/ec2-instance-policy.json`. Add it as an inline policy on the EC2 role, alongside the existing `AmazonEC2ContainerRegistryReadOnly` and `AmazonSSMManagedInstanceCore` policies. It grants read-only access to the boot script, the SSTable operations the engine needs, and log-stream writes to the two named log groups. The EC2 role must not have permission to overwrite the boot script.

### Launch Amazon Linux 2023 EC2

1. Make sure the EC2 role is attached to the instance. It needs ECR read access, the S3 permissions above, the CloudWatch Logs permissions, and `AmazonSSMManagedInstanceCore` if you want Systems Manager access.
2. Create `/lsm-lab/backend` and `/lsm-lab/frontend` in CloudWatch Logs in `ap-southeast-2`.
3. In the EC2 launch wizard, select an x86-64 Amazon Linux 2023 AMI, attach the role, and paste the complete contents of `deploy/aws/ec2-user-data.sh` into **Advanced details → User data**.
4. Allow inbound HTTP port 80 from the addresses that should view the lab. Keep backend port 8080 private; the script binds it only to localhost on the instance.

The user-data script installs Docker and the AWS CLI, writes non-secret deployment settings, and enables `lsm-deploy.service`. The service downloads the latest boot script from S3 at every boot, finds the newest shared timestamp tag in ECR, pulls both images, and starts the containers with CloudWatch logging. Amazon Linux 2023 includes AWS CLI v2, and AWS documents the Docker installation steps used by the bootstrap. [Amazon Linux 2023 AWS CLI v2](https://docs.aws.amazon.com/linux/al2023/ug/awscli2.html), [AWS Docker installation guidance](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/install-docker.html)

Check deployment on EC2:

```bash
sudo systemctl status lsm-deploy.service
sudo journalctl -u lsm-deploy.service -n 100 --no-pager
docker ps
docker logs --tail 100 lsm-backend
```

After pushing a new matching timestamp tag to both ECR repositories, restart the service to deploy without rebooting:

```bash
sudo systemctl restart lsm-deploy.service
```

No email password or AWS access key is needed in `.env`, user data, or the S3 script. AWS API access comes from the attached EC2 role. Boot user data normally runs on the first launch only; the installed systemd service is what performs the deployment on later boots. [EC2 user data behavior](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/user-data.html)

## Still to complete or verify

- Confirm both S3 buckets' regions and the EC2 role's bucket-scoped permissions.
- Confirm CloudWatch log groups exist in the region configured in `docker-compose.aws.yml`, and grant the EC2 role the required CloudWatch Logs permissions.
- Sign in locally to AWS CLI and confirm the identity can push to both ECR repositories.
- Build and manually push versioned images from VS Code; no image push has been confirmed yet.
- Launch/configure EC2, attach the instance role, install or enable Docker and Systems Manager access, and run the image tags from ECR.
- Verify security-group access, frontend-to-backend connectivity, CloudWatch output, and the application's real S3 integration.
- Check AWS Budgets/alerts and monitor usage. Free-plan credits do not guarantee that every service or usage pattern has zero cost.
