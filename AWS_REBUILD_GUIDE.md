# Rebuild the LSM deployment in a new AWS account

This guide recreates the LSM demo in a fresh AWS account. It uses CodeCommit for source, CodePipeline to trigger builds, CodeBuild to build and publish both container images, ECR to store the images, S3 for LSM data and the EC2 deployment script, EC2 to run the app, and CloudWatch Logs for output.

The pipeline builds and publishes images automatically after commits to `main`. It does not automatically contact EC2; after a successful pipeline run, connect to EC2 and run one command to deploy the newest images.

## What is and is not recovered

- Source code and deployment files can be restored from a trusted copy of this repository. Keep a private Git mirror or another source backup outside the AWS account.
- ECR images can be rebuilt from source; the pipeline publishes new images to the new account.
- EC2 instances, IAM roles, pipelines, log groups, and S3 buckets must be created again in the new account.
- S3 data, CloudWatch history, and other resources from an inaccessible account are not recreated by this guide. Recover or export them from the original account first if they matter. A new S3 bucket starts empty.

## Pick values for the new account

Choose one AWS region and use it for CodeCommit, CodePipeline, CodeBuild, ECR, EC2, CloudWatch, and both S3 buckets. The examples below use Sydney (`ap-southeast-2`); CodeCommit supports Sydney. [CodeCommit supported regions](https://docs.aws.amazon.com/codecommit/latest/userguide/regions.html)

Record these values before creating resources:

| Value | Example | Where it is used |
| --- | --- | --- |
| AWS account ID | `<12-digit-account-id>` | ECR image URIs and IAM policy ARNs |
| AWS region | `ap-southeast-2` | All project resources |
| Application data bucket | `lsm-data-<unique-suffix>` | Java LSM objects under `lsm-java/` |
| Deployment script bucket | `lsm-deploy-<unique-suffix>` | `deploy/boot-deploy.sh` |
| CodeCommit repository | `lsm-tree` | Source repository |
| Pipeline branch | `main` | Automatic build trigger |

S3 bucket names must be globally unique. Keep both buckets private with Block Public Access enabled and default encryption. The deployment bucket is separate from the application data bucket. CodePipeline will also use an artifact bucket for its temporary pipeline files; keep that bucket private too.

## 1. Prepare the source for the new account

Make a private copy or fork of this repository. Before the first push, update the account-specific values in these files:

1. `deploy/aws/codebuild-build-and-publish.sh`
   - Set `AWS_ACCOUNT_ID`, `AWS_REGION`, and `DEPLOY_SCRIPT_BUCKET` to the new values.
2. `deploy/aws/ec2-user-data.sh`
   - Set `AWS_ACCOUNT_ID`, `AWS_REGION`, `CLOUDWATCH_REGION`, `S3_BUCKET` (the application data bucket), and `DEPLOY_SCRIPT_BUCKET`.
3. `deploy/aws/codebuild-publish-policy.json`
   - Replace the account ID, region, and deployment bucket in its ECR and S3 ARNs.
4. `deploy/aws/ec2-instance-policy.json`
   - Replace the account ID, region, application bucket, deployment bucket, and log-group ARNs.

Keep the ECR repository names as `lsm-engine` and `lsm-frontend`, unless you also change them in `deploy/aws/codebuild-build-and-publish.sh` and `deploy/aws/boot-deploy.sh`. Keep the CloudWatch log-group names as `/lsm-lab/backend` and `/lsm-lab/frontend`, or update both the EC2 policy and deployment script consistently.

Do not put AWS access keys, Docker Hub tokens, passwords, or local `.env` values in the repository. Local `.env` files must stay uncommitted. The EC2 and CodeBuild service roles provide their AWS credentials at runtime.

## 2. Create the S3 buckets

In the S3 console, create two general-purpose buckets in the chosen region:

1. The application data bucket, for example `lsm-data-<unique-suffix>`.
2. The deployment bucket, for example `lsm-deploy-<unique-suffix>`.

For both, retain Block Public Access and default encryption. The deployment bucket will receive the boot script from CodeBuild at this object key:

```text
deploy/boot-deploy.sh
```

The app data bucket stores the Java engine's `lsm-java/MANIFEST` object and `lsm-java/sstables/*`. Do not put the boot script or pipeline artifact files in this data bucket.

## 3. Create the ECR repositories

In **Amazon ECR → Private registry → Create repository**, create:

- `lsm-engine`
- `lsm-frontend`

Use private visibility. Tag immutability is compatible with the build script: each CodeBuild run generates a new shared tag for both images.

## 4. Create CloudWatch log groups

In CloudWatch Logs, in the chosen region, create:

- `/lsm-lab/backend`
- `/lsm-lab/frontend`

The deployment script uses Docker's `awslogs` driver and the stream names `ec2-backend` and `ec2-frontend`. Do not replace `awslogs-stream` with the ECS-only `awslogs-stream-prefix` option for this direct Docker deployment. [Docker `awslogs` driver options](https://docs.docker.com/engine/logging/drivers/awslogs/)

## 5. Create the EC2 instance role

Create an IAM role for **EC2** with EC2 as its trusted service. Attach:

- `AmazonEC2ContainerRegistryReadOnly` for pulling images from ECR.
- `AmazonSSMManagedInstanceCore` if you want to connect through Systems Manager.
- An inline policy based on `deploy/aws/ec2-instance-policy.json`.

The inline policy should grant:

- `s3:GetObject` on `arn:aws:s3:::<DEPLOY_BUCKET>/deploy/boot-deploy.sh`.
- `s3:GetObject`, `s3:PutObject`, and `s3:DeleteObject` on `arn:aws:s3:::<APP_DATA_BUCKET>/lsm-java/MANIFEST` and `arn:aws:s3:::<APP_DATA_BUCKET>/lsm-java/sstables/*`.
- `logs:CreateLogStream`, `logs:DescribeLogStreams`, and `logs:PutLogEvents` on the two project log groups and their streams.

Replace the placeholders with the actual new account ID, region, and bucket names before saving the policy. Attach this role to the EC2 instance as its **instance profile**; do not put access keys in EC2 user data or containers.

## 6. Create the CodeCommit source repository

Create a CodeCommit repository named `lsm-tree` in the chosen region. Push the prepared source to its `main` branch. The identity that pushes needs `codecommit:GitPull` and `codecommit:GitPush` permissions for the repository.

For HTTPS Git access using the AWS CLI credential helper, configure Git on the developer's computer:

```powershell
git config --global credential.helper '!aws codecommit credential-helper $@'
git config --global credential.UseHttpPath true
```

Then add the new repository as a remote and push `main`:

```powershell
git remote add codecommit https://git-codecommit.<REGION>.amazonaws.com/v1/repos/lsm-tree
git push codecommit main
```

If the `codecommit` remote already exists, use `git remote set-url codecommit <URL>` instead. Confirm that the CodeCommit `main` branch contains `buildspec.yml` and the `deploy/aws/` files before configuring the pipeline.

## 7. Create the CodeBuild project

Create a CodeBuild project named `lsm-build-publish`:

- Source provider: **CodePipeline**.
- Environment: managed Linux x86_64 image with Docker support; Amazon Linux Standard `6.0` or another current supported standard image is suitable.
- Compute: on-demand, container mode; start with a small compute size.
- Privileged mode: **enabled**, because the project builds Docker images.
- VPC: none, unless the VPC has working outbound access to ECR, S3, package sources, and the Docker base-image registry.
- Buildspec: **Use a buildspec file**; leave the name blank to use the root `buildspec.yml`.
- Build artifacts: **No artifacts**. The build pushes images to ECR and uploads the boot script to S3.
- Logs: enable CloudWatch Logs.

Allow the console to create the CodeBuild service role. Attach an inline policy based on `deploy/aws/codebuild-publish-policy.json` to that **CodeBuild role**. Replace all account, region, and bucket placeholders first. It must include:

- `ecr:GetAuthorizationToken` on `Resource: "*"`.
- ECR upload actions on both repository ARNs.
- `s3:PutObject` to `<DEPLOY_BUCKET>/deploy/boot-deploy.sh`.
- `s3:GetBucketLocation` on the deployment bucket.

Keep the permissions AWS created for CodeBuild CloudWatch logs and CodePipeline artifacts. Do not attach this policy to the EC2 role.

The root `buildspec.yml` runs `deploy/aws/codebuild-build-and-publish.sh`. That script builds the backend and frontend images for `linux/amd64`, pushes both with the same unique tag, and uploads `boot-deploy.sh` to the deployment bucket. CodeBuild obtains credentials from its service role; it does not need a saved access key.

## 8. Create the CodePipeline pipeline

Create a CodePipeline pipeline named `lsm-pipeline` in the same region:

1. Choose pipeline type V2 and a new pipeline service role.
2. Source: AWS CodeCommit, repository `lsm-tree`, branch `main`.
3. Enable the EventBridge rule for automatic source changes. The normal CodeCommit source artifact format is sufficient; full clone is not needed.
4. Build: AWS CodeBuild project `lsm-build-publish`.
5. Skip test and deploy stages for this workflow. The EC2 restart is currently a manual step.
6. Let the pipeline create or select a private S3 artifact bucket.

When a commit is pushed to `main`, CodePipeline triggers CodeBuild. Check the pipeline execution and CodeBuild CloudWatch log before deploying. A successful build should report the release tag and publish both ECR images plus the boot script.

## 9. Launch and configure EC2

Launch an x86-64 Amazon Linux 2023 instance in the same region:

- Attach the EC2 role created above.
- Paste the complete, account-adjusted contents of `deploy/aws/ec2-user-data.sh` into **Advanced details → User data**.
- Enable the instance metadata endpoint and require IMDSv2. Set the metadata response hop limit to `2` so the backend container can obtain the EC2 role credentials.
- Give the instance outbound connectivity to AWS services and package/image sources.
- Allow inbound HTTP port `80` from the audience that should view the project. Keep backend port `8080` private.
- Use Systems Manager Session Manager when available; otherwise use a restricted SSH source.

The user-data script installs Docker/AWS CLI and enables `lsm-deploy.service`. If the instance was created without user data, that service and Docker will not exist; rerun the bootstrap script manually or launch a correctly configured instance.

## 10. Deploy each source change

After a commit is pushed to `main`:

1. Wait for CodePipeline and CodeBuild to succeed.
2. Connect to the EC2 instance.
3. Run:

```bash
sudo systemctl restart lsm-deploy.service
```

The service downloads the current boot script from S3, selects the newest tag shared by both ECR repositories, pulls both images, and starts the containers.

Check the deployment:

```bash
sudo systemctl status lsm-deploy.service --no-pager
sudo journalctl -u lsm-deploy.service -n 100 --no-pager
sudo docker ps
```

Open `http://<EC2-public-IPv4>` to view the app. Check application logs in CloudWatch Logs under `/lsm-lab/backend` and `/lsm-lab/frontend`.

## Troubleshooting checklist

- **CodeBuild `ecr:GetAuthorizationToken` denied:** attach the ECR/S3 publish policy to the CodeBuild service role, not the EC2 or CodePipeline role.
- **Java build failure:** inspect the first Maven compiler error in the CodeBuild log; the final Dockerfile line is only the failed build step.
- **`lsm-deploy.service` missing or Docker missing:** the EC2 bootstrap user data did not run. Run `deploy/aws/ec2-user-data.sh` on the instance as root or relaunch with it as user data.
- **`awslogs` unknown log option:** use Docker's `awslogs-stream` option, not ECS `awslogs-stream-prefix`.
- **S3 AccessDenied:** verify the EC2 role allows the deployment object in the deployment bucket and `lsm-java/MANIFEST`/`lsm-java/sstables/*` in the application data bucket.
- **ECR pull denied:** confirm the instance role has `AmazonEC2ContainerRegistryReadOnly` and the ECR repositories are in the configured region/account.
- **Container cannot access S3:** check the app bucket name/region, EC2 role, IMDSv2 requirement, and metadata hop limit of `2`.
- **CloudWatch logs absent:** confirm log groups exist in the configured region and the EC2 role has log-stream write permissions.
- **HTTP page unreachable:** check that frontend container is running, EC2 has a public route/address as intended, and the security group allows port `80`.

## Cost and security notes

CodeBuild, CodePipeline, ECR storage, S3, CloudWatch Logs, EC2, and its attached storage can incur charges. Credits or free-tier offers do not guarantee every usage pattern is free. Set a budget alert and stop or remove resources when they are no longer needed.

Use IAM roles for CodeBuild and EC2. Do not commit long-term AWS access keys, passwords, `.env` files, or registry tokens. Keep S3 buckets private and grant each role only the actions and resource ARNs it needs.

## AWS references

- [CodeCommit regions](https://docs.aws.amazon.com/codecommit/latest/userguide/regions.html)
- [CodeBuild project creation and Docker privileged mode](https://docs.aws.amazon.com/codebuild/latest/userguide/create-project.html)
- [CodePipeline CodeCommit source stage](https://docs.aws.amazon.com/codepipeline/latest/userguide/action-reference-CodeCommit.html)
- [Docker CloudWatch `awslogs` driver](https://docs.docker.com/engine/logging/drivers/awslogs/)
- [EC2 user data](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/user-data.html)
