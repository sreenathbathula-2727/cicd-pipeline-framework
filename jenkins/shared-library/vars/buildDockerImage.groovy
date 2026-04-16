#!/usr/bin/env groovy
/**
 * buildDockerImage — Global Pipeline Library step
 *
 * Builds a Docker image with BuildKit caching, tags it with the Git SHA
 * and a semantic version (if on a release branch), then pushes to ECR or ACR.
 *
 * Usage:
 *   buildDockerImage(
 *     imageName:    'order-service',
 *     registry:     '123456789.dkr.ecr.us-east-1.amazonaws.com',
 *     dockerfile:   'Dockerfile',          // optional, default: Dockerfile
 *     context:      '.',                   // optional, default: .
 *     buildArgs:    ['APP_VERSION': '1.0'],// optional
 *     platforms:    'linux/amd64',         // optional, default: linux/amd64
 *     pushLatest:   true                   // optional, default: false
 *   )
 */

def call(Map config = [:]) {
    // ── Defaults ──────────────────────────────────────────────────────────────
    String imageName    = config.imageName    ?: error('buildDockerImage: imageName is required')
    String registry     = config.registry     ?: error('buildDockerImage: registry is required')
    String dockerfile   = config.dockerfile   ?: 'Dockerfile'
    String context      = config.context      ?: '.'
    String platforms    = config.platforms    ?: 'linux/amd64'
    boolean pushLatest  = config.containsKey('pushLatest') ? config.pushLatest : false
    Map buildArgs       = config.buildArgs    ?: [:]

    // ── Derived values ────────────────────────────────────────────────────────
    String gitSha       = sh(script: 'git rev-parse --short HEAD', returnStdout: true).trim()
    String branchName   = env.BRANCH_NAME    ?: 'unknown'
    String buildNumber  = env.BUILD_NUMBER   ?: '0'
    String timestamp    = sh(script: 'date +%Y%m%d%H%M%S', returnStdout: true).trim()

    String imageTag     = "${gitSha}-${buildNumber}"
    String fullImage    = "${registry}/${imageName}"
    String cacheImage   = "${fullImage}:cache-${branchName.replaceAll('/', '-')}"

    // ── Assemble --build-arg flags ─────────────────────────────────────────
    String buildArgFlags = buildArgs.collect { k, v ->
        "--build-arg ${k}=${v}"
    }.join(' ')

    echo "=== Building Docker Image ==="
    echo "Image:      ${fullImage}:${imageTag}"
    echo "Dockerfile: ${dockerfile}"
    echo "Context:    ${context}"
    echo "Platforms:  ${platforms}"

    // ── Registry login ────────────────────────────────────────────────────────
    _loginToRegistry(registry)

    // ── Build with BuildKit layer cache ───────────────────────────────────────
    sh """
        set -euo pipefail
        export DOCKER_BUILDKIT=1

        docker buildx build \\
            --file ${dockerfile} \\
            --platform ${platforms} \\
            --cache-from type=registry,ref=${cacheImage} \\
            --cache-to   type=registry,ref=${cacheImage},mode=max \\
            --tag ${fullImage}:${imageTag} \\
            --tag ${fullImage}:${branchName.replaceAll('/', '-')} \\
            ${buildArgFlags} \\
            --build-arg BUILD_DATE=${timestamp} \\
            --build-arg GIT_SHA=${gitSha} \\
            --build-arg BUILD_NUMBER=${buildNumber} \\
            --provenance=true \\
            --sbom=true \\
            --push \\
            ${context}
    """

    // ── Optionally push :latest ───────────────────────────────────────────────
    if (pushLatest && branchName == 'main') {
        sh """
            docker buildx imagetools create \\
                --tag ${fullImage}:latest \\
                ${fullImage}:${imageTag}
        """
        echo "Pushed :latest tag"
    }

    // ── Store image reference for downstream steps ────────────────────────────
    env.DOCKER_IMAGE     = "${fullImage}:${imageTag}"
    env.DOCKER_IMAGE_TAG = imageTag
    env.GIT_SHA          = gitSha

    echo "=== Build complete: ${env.DOCKER_IMAGE} ==="
    return env.DOCKER_IMAGE
}

// ── Private: detect registry type and authenticate ────────────────────────────
private void _loginToRegistry(String registry) {
    if (registry.contains('amazonaws.com')) {
        // AWS ECR — uses instance role or assumed role
        String region = registry.split('\\.')[3]
        sh """
            aws ecr get-login-password --region ${region} \\
                | docker login --username AWS --password-stdin ${registry}
        """
    } else if (registry.contains('azurecr.io')) {
        // Azure ACR — uses workload identity or service principal
        withCredentials([
            usernamePassword(
                credentialsId: 'acr-service-principal',
                usernameVariable: 'ACR_USER',
                passwordVariable: 'ACR_PASS'
            )
        ]) {
            sh "echo \${ACR_PASS} | docker login ${registry} -u \${ACR_USER} --password-stdin"
        }
    } else if (registry.contains('gcr.io') || registry.contains('pkg.dev')) {
        // GCP Artifact Registry
        sh "gcloud auth configure-docker ${registry} --quiet"
    } else {
        // Generic Docker registry
        withCredentials([
            usernamePassword(
                credentialsId: 'docker-registry-credentials',
                usernameVariable: 'DOCKER_USER',
                passwordVariable: 'DOCKER_PASS'
            )
        ]) {
            sh "echo \${DOCKER_PASS} | docker login ${registry} -u \${DOCKER_USER} --password-stdin"
        }
    }
}
