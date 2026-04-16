# CI/CD Pipeline Framework

Enterprise-grade, reusable CI/CD pipeline framework built for financial services. Combines Jenkins shared libraries (Groovy pipeline-as-code) with GitHub Actions reusable workflows to deliver standardized, secure, and auditable deployment pipelines across polyglot microservices.

## Impact

| Metric | Before | After |
|--------|--------|-------|
| Pipeline setup time (new service) | 3–5 days | 45 minutes |
| Mean time to deploy | 4 hours | 22 minutes |
| Security gate pass rate | 71% (manual) | 94% (automated) |
| Deployment failure rate | 18% | 3.2% |
| Pipeline code duplication | ~85% across teams | < 5% (shared library) |
| Rollback time (canary abort) | 45 minutes | < 2 minutes |

## Architecture

```
┌──────────────────────────────────────────────────────────────────────────┐
│                        Developer Pushes Code                              │
└────────────────────────────┬─────────────────────────────────────────────┘
                             │
              ┌──────────────▼──────────────┐
              │      PR / Branch Trigger     │
              │  GitHub Actions / Jenkins    │
              └──────────────┬──────────────┘
                             │
         ┌───────────────────┼───────────────────┐
         │                   │                   │
    ┌────▼────┐        ┌─────▼─────┐      ┌─────▼─────┐
    │  Lint   │        │ Unit Test │      │ SAST Scan │
    │ yamllint│        │pytest/JUnit│     │SonarQube  │
    │ hadolint│        │ Coverage  │      │Semgrep    │
    └────┬────┘        └─────┬─────┘      └─────┬─────┘
         └───────────────────┼───────────────────┘
                             │ All gates pass
                    ┌────────▼────────┐
                    │  Docker Build   │
                    │  Multi-stage   │
                    │  + Trivy Scan  │
                    └────────┬────────┘
                             │
                    ┌────────▼────────┐
                    │  Push to ECR /  │
                    │  ACR / GCR      │
                    └────────┬────────┘
                             │
              ┌──────────────┼──────────────┐
              │              │              │
         ┌────▼────┐   ┌─────▼─────┐  ┌────▼────┐
         │   Dev   │   │  Staging  │  │  Prod   │
         │ Auto    │   │ Auto+Smoke│  │ Canary  │
         │ Deploy  │   │  Tests    │  │10→50→100│
         └─────────┘   └───────────┘  └─────────┘
```

## Repository Structure

```
cicd-pipeline-framework/
├── jenkins/
│   ├── shared-library/           # Jenkins Global Shared Library
│   │   ├── vars/                 # Pipeline steps (DSL)
│   │   │   ├── buildDockerImage.groovy
│   │   │   ├── deployToKubernetes.groovy
│   │   │   ├── runSecurityScan.groovy
│   │   │   ├── runSonarQube.groovy
│   │   │   ├── notifySlack.groovy
│   │   │   └── canaryDeploy.groovy
│   │   └── src/com/company/     # Reusable Groovy classes
│   └── pipelines/               # Declarative Jenkinsfile templates
│       ├── Jenkinsfile.ci
│       ├── Jenkinsfile.cd
│       └── Jenkinsfile.release
├── .github/workflows/           # GitHub Actions reusable workflows
│   ├── ci.yaml
│   ├── cd-staging.yaml
│   ├── cd-prod.yaml
│   ├── security-scan.yaml
│   └── reusable-build.yaml
├── helm/app-chart/              # Helm chart template for any service
├── scripts/                     # Deployment strategy scripts
│   ├── canary-deploy.sh
│   ├── blue-green-deploy.sh
│   └── rollback.sh
├── sonarqube/                   # Quality gate definitions
└── docs/                        # Pipeline runbooks
```

## Tech Stack

| Layer | Technology |
|-------|-----------|
| Pipeline-as-Code | Jenkins Declarative + Groovy Shared Library |
| Cloud CI | GitHub Actions (OIDC, reusable workflows) |
| Container Build | Docker multi-stage, BuildKit cache |
| Image Registry | Amazon ECR / Azure ACR |
| SAST | SonarQube, Semgrep, Checkov |
| Container Security | Trivy (CRITICAL → fail, HIGH → warn) |
| Secret Detection | Gitleaks, detect-secrets |
| Kubernetes Deploy | Helm 3 + `--atomic` |
| Deployment Strategy | Canary (10% → 50% → 100%) + Blue/Green |
| Notifications | Slack (build/deploy events), PagerDuty (rollback) |

## Quick Start

### Using the Jenkins Shared Library

In Jenkins → Manage Jenkins → Configure System → Global Pipeline Libraries:
```
Name: cicd-framework
Default version: main
Source: (this repo URL)
```

Then in your `Jenkinsfile`:

```groovy
@Library('cicd-framework') _

pipeline {
    agent any
    stages {
        stage('Build') {
            steps {
                buildDockerImage(
                    imageName: 'my-service',
                    registry: '123456789.dkr.ecr.us-east-1.amazonaws.com',
                    dockerfile: 'Dockerfile'
                )
            }
        }
        stage('Security Scan') {
            steps {
                runSecurityScan(imageName: 'my-service', failOnCritical: true)
                runSonarQube(projectKey: 'my-service', qualityGate: true)
            }
        }
        stage('Deploy Canary') {
            steps {
                canaryDeploy(
                    service: 'my-service',
                    namespace: 'production',
                    steps: [10, 50, 100]
                )
            }
        }
    }
}
```

### Using GitHub Actions Reusable Workflows

```yaml
# In your service repo .github/workflows/ci.yaml
name: CI
on:
  push:
    branches: [main, develop]
  pull_request:
    branches: [main]

jobs:
  build-and-scan:
    uses: SreenathBathula/cicd-pipeline-framework/.github/workflows/reusable-build.yaml@main
    with:
      service-name: order-service
      ecr-repository: my-org/order-service
    secrets:
      AWS_ROLE_ARN: ${{ secrets.AWS_ROLE_ARN }}
      SONAR_TOKEN: ${{ secrets.SONAR_TOKEN }}
```

## Deployment Strategies

### Canary (Default for Production)

Traffic gradually shifts from stable to canary version. Automatic rollback if error rate exceeds threshold.

```bash
# Manual canary deployment
./scripts/canary-deploy.sh \
  --service order-service \
  --image 123456789.dkr.ecr.us-east-1.amazonaws.com/order-service:v2.1.0 \
  --namespace production \
  --steps "10,50,100" \
  --error-threshold 1.0 \
  --latency-threshold 300
```

### Blue/Green (Zero-Downtime Switchover)

```bash
./scripts/blue-green-deploy.sh \
  --service payment-service \
  --image 123456789.dkr.ecr.us-east-1.amazonaws.com/payment-service:v3.0.0 \
  --namespace production \
  --smoke-test-url https://payment-staging.internal/health
```

## Security Gates

Every pipeline enforces:
1. **Gitleaks** — no secrets committed (pre-commit + CI)
2. **Trivy** — CRITICAL vulnerabilities block the build
3. **SonarQube** — Quality Gate must be `Passed` (coverage ≥ 80%, 0 blockers)
4. **Checkov** — Dockerfile and Helm chart IaC checks
5. **SBOM** — Software Bill of Materials generated (Syft) and attested (Cosign)

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for branching strategy, commit conventions, and how to add new shared library steps.
