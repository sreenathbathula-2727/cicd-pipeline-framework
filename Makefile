# CI/CD Pipeline Framework — Makefile
# Targets for local development, testing, and validation

SHELL := /bin/bash
.DEFAULT_GOAL := help

SERVICE      ?= app
NAMESPACE    ?= development
IMAGE_TAG    ?= local
ECR_REGISTRY ?= 123456789012.dkr.ecr.us-east-1.amazonaws.com
CHART        := helm/app-chart

.PHONY: help lint lint-yaml lint-docker lint-shell lint-helm test test-unit \
        build push security-scan sonar canary-deploy blue-green rollback \
        helm-template helm-lint validate-jenkins clean

# ── Help ──────────────────────────────────────────────────────────────────────
help:
	@echo ""
	@echo "CI/CD Pipeline Framework"
	@echo "════════════════════════"
	@grep -E '^[a-zA-Z_-]+:.*?## .*$$' $(MAKEFILE_LIST) \
	    | sort | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-25s\033[0m %s\n", $$1, $$2}'
	@echo ""

# ── Lint ──────────────────────────────────────────────────────────────────────
lint: lint-yaml lint-docker lint-shell lint-helm ## Run all linters

lint-yaml:  ## Lint YAML files
	@echo "==> yamllint"
	yamllint -c .yamllint .

lint-docker: ## Lint Dockerfiles with hadolint
	@echo "==> hadolint"
	@find . -name 'Dockerfile*' -not -path '*/.terraform/*' \
	    | xargs -I{} hadolint {}

lint-shell: ## Lint shell scripts with shellcheck
	@echo "==> shellcheck"
	shellcheck scripts/*.sh

lint-helm: ## Lint Helm chart
	@echo "==> helm lint"
	helm lint $(CHART) --values $(CHART)/values.yaml
	helm lint $(CHART) --values $(CHART)/values-prod.yaml

# ── Tests ─────────────────────────────────────────────────────────────────────
test: test-unit ## Run all tests

test-unit: ## Run Python unit tests with coverage
	@echo "==> pytest"
	python -m pytest tests/ \
	    --cov=. \
	    --cov-report=term-missing \
	    --cov-report=xml:coverage.xml \
	    --cov-fail-under=80 \
	    --junitxml=test-results.xml \
	    -v

# ── Build ─────────────────────────────────────────────────────────────────────
build: ## Build Docker image locally
	@echo "==> docker build"
	DOCKER_BUILDKIT=1 docker build \
	    --tag $(ECR_REGISTRY)/$(SERVICE):$(IMAGE_TAG) \
	    --build-arg BUILD_DATE=$(shell date -u +%Y-%m-%dT%H:%M:%SZ) \
	    --build-arg GIT_SHA=$(shell git rev-parse --short HEAD) \
	    .

push: build ## Build and push to ECR
	@echo "==> ecr push"
	aws ecr get-login-password --region us-east-1 \
	    | docker login --username AWS --password-stdin $(ECR_REGISTRY)
	docker push $(ECR_REGISTRY)/$(SERVICE):$(IMAGE_TAG)

# ── Security ──────────────────────────────────────────────────────────────────
security-scan: ## Run Trivy on the local Docker image
	@echo "==> trivy"
	docker run --rm \
	    -v /var/run/docker.sock:/var/run/docker.sock \
	    aquasec/trivy:latest image \
	        --severity CRITICAL,HIGH \
	        --exit-code 1 \
	        $(ECR_REGISTRY)/$(SERVICE):$(IMAGE_TAG)

gitleaks: ## Scan for secrets
	@echo "==> gitleaks"
	docker run --rm \
	    -v $(shell pwd):/repo \
	    zricethezav/gitleaks:latest detect \
	    --source=/repo --exit-code=1 --verbose

sonar: ## Run SonarQube analysis locally (requires SONAR_TOKEN)
	@echo "==> sonarqube"
	docker run --rm \
	    -e SONAR_HOST_URL="$(SONAR_URL)" \
	    -e SONAR_TOKEN="$(SONAR_TOKEN)" \
	    -v $(shell pwd):/usr/src \
	    sonarsource/sonar-scanner-cli

# ── Helm ──────────────────────────────────────────────────────────────────────
helm-template: ## Render Helm templates locally
	@echo "==> helm template"
	helm template $(SERVICE) $(CHART) \
	    --namespace $(NAMESPACE) \
	    --values $(CHART)/values.yaml \
	    --debug

helm-install-dev: ## Install/upgrade chart in dev
	helm upgrade --install $(SERVICE) $(CHART) \
	    --namespace development \
	    --create-namespace \
	    --values $(CHART)/values.yaml \
	    --set image.tag=$(IMAGE_TAG) \
	    --atomic --wait

helm-diff: ## Show diff for pending upgrade (requires helm-diff plugin)
	helm diff upgrade $(SERVICE) $(CHART) \
	    --namespace $(NAMESPACE) \
	    --values $(CHART)/values.yaml \
	    --set image.tag=$(IMAGE_TAG)

# ── Deploy ────────────────────────────────────────────────────────────────────
canary-deploy: ## Run canary deployment (set IMAGE=<full-image>)
	@[[ -n "$(IMAGE)" ]] || (echo "Set IMAGE=<full-image:tag>"; exit 1)
	./scripts/canary-deploy.sh \
	    --service $(SERVICE) \
	    --image $(IMAGE) \
	    --namespace $(NAMESPACE) \
	    --steps "10,50,100"

blue-green: ## Run blue/green deployment (set IMAGE=<full-image>)
	@[[ -n "$(IMAGE)" ]] || (echo "Set IMAGE=<full-image:tag>"; exit 1)
	./scripts/blue-green-deploy.sh \
	    --service $(SERVICE) \
	    --image $(IMAGE) \
	    --namespace $(NAMESPACE)

rollback: ## Rollback to previous Helm revision
	./scripts/rollback.sh \
	    --service $(SERVICE) \
	    --namespace $(NAMESPACE)

# ── Validation ────────────────────────────────────────────────────────────────
validate-jenkins: ## Validate Jenkinsfile syntax (requires Jenkins CLI)
	@for f in jenkins/pipelines/Jenkinsfile.*; do \
	    echo "Validating: $$f"; \
	    java -jar jenkins-cli.jar -s "$(JENKINS_URL)" declarative-linter < "$$f"; \
	done

validate-promtool: ## Validate Prometheus alert rules
	@docker run --rm \
	    -v $(shell pwd)/monitoring:/monitoring \
	    prom/prometheus:latest \
	    promtool check rules /monitoring/alerts/*.yaml

# ── Cleanup ───────────────────────────────────────────────────────────────────
clean: ## Remove generated artifacts
	rm -f coverage.xml test-results.xml trivy*.* checkov*.* .trivyignore
	find . -type d -name __pycache__ -exec rm -rf {} + 2>/dev/null || true
	find . -name "*.pyc" -delete 2>/dev/null || true
