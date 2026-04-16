# Pipeline Guide

## Overview

This framework provides two primary CI/CD delivery paths:

| Path | When to Use |
|------|-------------|
| **Jenkins Shared Library** | Enterprise on-prem or hybrid cloud; fine-grained Groovy control |
| **GitHub Actions Reusable Workflows** | Cloud-native; GitHub-hosted runners; OIDC auth |

Both paths enforce identical security gates and support the same deployment strategies.

---

## Pipeline Stages

```
Code Push
    │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 1: Lint & Static Analysis                  │
│  ├── yamllint                                     │
│  ├── hadolint (Dockerfile)                        │
│  ├── shellcheck                                   │
│  └── Checkov (Helm/Terraform)                     │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 2: Secret Detection                        │
│  └── Gitleaks (full git history)                  │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 3: Unit Tests                              │
│  ├── pytest / JUnit                               │
│  ├── Coverage ≥ 80% enforced                     │
│  └── Results published as JUnit artifacts         │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 4: SAST                                    │
│  ├── SonarQube scan                               │
│  └── Quality Gate poll (blocks pipeline)          │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 5: Docker Build & Push                     │
│  ├── BuildKit multi-stage build                   │
│  ├── Layer cache via registry                     │
│  ├── Push to ECR (OIDC, no long-lived creds)      │
│  └── SBOM + Provenance attestation                │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 6: Container Vulnerability Scan            │
│  ├── Trivy: CRITICAL → fail, HIGH → warn          │
│  └── SARIF uploaded to GitHub Security tab        │
└──────────────────┬───────────────────────────────┘
                   │
    ▼ (only on main / release branches)
┌──────────────────────────────────────────────────┐
│  Stage 7: Deploy Dev (automatic)                  │
│  └── helm upgrade --install --atomic              │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 8: Integration Tests                       │
│  └── pytest integration suite against dev env     │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 9: Deploy Staging (automatic)              │
│  ├── helm upgrade --install --atomic              │
│  ├── Smoke tests                                  │
│  └── k6 load test (5 min, 20 VUs)                │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 10: Production Approval Gate               │
│  ├── Requires: sre-team or release-managers       │
│  ├── Change ticket number input                   │
│  └── 4-hour timeout                               │
└──────────────────┬───────────────────────────────┘
                   │
    ▼
┌──────────────────────────────────────────────────┐
│  Stage 11: Production Canary                      │
│  ├── 10% → monitor 5min → auto-proceed           │
│  ├── 50% → monitor 5min → manual approval        │
│  └── 100% → smoke test → done                    │
└──────────────────────────────────────────────────┘
```

---

## Security Gates

| Gate | Tool | Failure Action |
|------|------|----------------|
| Dockerfile lint | hadolint | Block PR |
| Secret scan | Gitleaks | Block PR |
| Unit test coverage | pytest-cov | Block (< 80%) |
| SAST quality gate | SonarQube | Block (QG ≠ OK) |
| CRITICAL CVEs | Trivy | Block build |
| HIGH CVEs | Trivy | Warning (build continues) |
| IaC misconfig | Checkov | Warning (customizable) |

---

## Environment Promotion Flow

```
feature/* ──────┐
hotfix/*  ──────┤
                ▼
           develop ──► Dev deploy (automatic)
                │
                ▼
            main ──► Staging deploy (automatic)
                │        + Integration tests
                │        + Load tests
                ▼
         release/v* ──► Production (canary, after approval)
```

---

## Jenkins Shared Library Reference

| Step | Description |
|------|-------------|
| `buildDockerImage()` | Build + push to ECR/ACR/GCR with BuildKit cache |
| `deployToKubernetes()` | Helm upgrade --install --atomic with smoke test |
| `runSecurityScan()` | Trivy scan with SARIF output |
| `runSonarQube()` | SonarQube scan + Quality Gate poll |
| `canaryDeploy()` | Progressive traffic shift with auto-rollback |
| `notifySlack()` | Rich Slack notifications with build context |

---

## Rollback Procedures

### Automatic Rollback (Canary)

Canary automatically rolls back when:
- Error rate > 1.0% for the monitored window
- p99 latency > 300ms for the monitored window

```bash
# Check canary status
helm status order-service -n production
kubectl get deployment order-service-canary -n production
```

### Manual Rollback

```bash
# Rollback to previous Helm revision
./scripts/rollback.sh --service order-service --namespace production \
  --reason "CHG0012345 - p99 latency spike"

# Rollback to specific image
./scripts/rollback.sh --service order-service --namespace production \
  --image 123456789.dkr.ecr.us-east-1.amazonaws.com/order-service:v1.9.2

# View Helm release history
helm history order-service -n production
```

---

## Adding a New Service

1. Copy `sonarqube/sonar-project.properties` to your service repo root
2. Add your service to the `matrix.service` list in `.github/workflows/ci.yaml`
3. Create `values-<env>.yaml` overrides for your service under `helm/app-chart/`
4. Set required secrets in GitHub (or Jenkins credentials):
   - `AWS_ROLE_ARN`
   - `ECR_REPOSITORY`
   - `SONAR_TOKEN`
   - `SLACK_BOT_TOKEN`

That's it. The reusable workflow handles the rest.
