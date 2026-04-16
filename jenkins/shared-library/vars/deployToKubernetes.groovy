#!/usr/bin/env groovy
/**
 * deployToKubernetes — Global Pipeline Library step
 *
 * Deploys a Helm chart to Kubernetes using `helm upgrade --install --atomic`.
 * Supports namespace creation, image tag injection, and post-deploy smoke tests.
 *
 * Usage:
 *   deployToKubernetes(
 *     service:      'order-service',
 *     namespace:    'production',
 *     image:        '123456789.dkr.ecr.us-east-1.amazonaws.com/order-service:abc123',
 *     chartPath:    'helm/app-chart',
 *     valuesFile:   'helm/app-chart/values-prod.yaml',
 *     kubeContext:  'arn:aws:eks:us-east-1:123:cluster/prod-cluster',  // optional
 *     timeout:      '10m',          // optional, default: 5m
 *     smokeTestUrl: 'https://...',  // optional
 *     dryRun:       false           // optional
 *   )
 */

def call(Map config = [:]) {
    String service      = config.service      ?: error('deployToKubernetes: service is required')
    String namespace    = config.namespace    ?: error('deployToKubernetes: namespace is required')
    String image        = config.image        ?: env.DOCKER_IMAGE ?: error('deployToKubernetes: image is required')
    String chartPath    = config.chartPath    ?: 'helm/app-chart'
    String valuesFile   = config.valuesFile   ?: ''
    String kubeContext  = config.kubeContext  ?: ''
    String timeout      = config.timeout      ?: '5m'
    String smokeTestUrl = config.smokeTestUrl ?: ''
    boolean dryRun      = config.dryRun       ?: false

    // Parse image:tag
    String[] imageParts = image.split(':')
    String imageRepo    = imageParts[0]
    String imageTag     = imageParts.length > 1 ? imageParts[1] : 'latest'
    String releaseTag   = image.contains('@sha256') ? image.split('@')[1][7..14] : imageTag

    echo "=== Deploying ${service} to ${namespace} ==="
    echo "Image: ${image}"
    echo "Chart: ${chartPath}"

    withKubeCredentials(kubeContext) {
        // Ensure namespace exists
        sh """
            kubectl get namespace ${namespace} 2>/dev/null \\
                || kubectl create namespace ${namespace}
            kubectl label namespace ${namespace} \\
                environment=${_envFromNamespace(namespace)} \\
                managed-by=helm \\
                --overwrite
        """

        // Helm upgrade
        String valuesFlag = valuesFile ? "--values ${valuesFile}" : ''
        String dryRunFlag = dryRun    ? '--dry-run'               : ''

        sh """
            set -euo pipefail

            helm upgrade --install ${service} ${chartPath} \\
                --namespace ${namespace} \\
                --set image.repository=${imageRepo} \\
                --set image.tag=${imageTag} \\
                --set deployment.revision=${releaseTag} \\
                ${valuesFlag} \\
                --timeout ${timeout} \\
                --atomic \\
                --cleanup-on-fail \\
                --history-max 10 \\
                --wait \\
                ${dryRunFlag}
        """

        if (!dryRun) {
            // Verify rollout
            sh """
                kubectl rollout status deployment/${service} \\
                    --namespace ${namespace} \\
                    --timeout=${timeout}
            """

            // Smoke test
            if (smokeTestUrl) {
                _runSmokeTest(smokeTestUrl, 5, 10)
            }

            // Print deployed image for audit log
            sh """
                kubectl get deployment ${service} -n ${namespace} \\
                    -o jsonpath='{.spec.template.spec.containers[0].image}' \\
                    | xargs echo "Deployed image:"
            """
        }
    }

    echo "=== Deployment complete: ${service}@${imageTag} → ${namespace} ==="
}

// ── Rollback to previous Helm revision ───────────────────────────────────────
def rollback(Map config = [:]) {
    String service   = config.service    ?: error('rollback: service is required')
    String namespace = config.namespace  ?: error('rollback: namespace is required')
    int    revision  = config.revision   ?: 0   // 0 = previous

    withKubeCredentials(config.kubeContext ?: '') {
        echo "=== Rolling back ${service} in ${namespace} to revision ${revision ?: 'previous'} ==="
        sh """
            helm rollback ${service} ${revision} \\
                --namespace ${namespace} \\
                --wait \\
                --timeout 5m
        """
        sh """
            kubectl rollout status deployment/${service} \\
                --namespace ${namespace} \\
                --timeout=5m
        """
    }
}

// ── Private helpers ───────────────────────────────────────────────────────────
private void withKubeCredentials(String kubeContext = '', Closure body) {
    if (kubeContext) {
        withCredentials([file(credentialsId: 'kubeconfig', variable: 'KUBECONFIG')]) {
            sh "kubectl config use-context ${kubeContext} --kubeconfig=\${KUBECONFIG}"
            body()
        }
    } else {
        // IAM role / workload identity handled externally
        body()
    }
}

private void _runSmokeTest(String url, int retries, int sleepSecs) {
    echo "Running smoke test: ${url}"
    retry(retries) {
        sleep sleepSecs
        def response = sh(
            script: "curl -sf -o /dev/null -w '%{http_code}' '${url}'",
            returnStdout: true
        ).trim()
        if (response != '200') {
            error("Smoke test failed — HTTP ${response} from ${url}")
        }
        echo "Smoke test passed (HTTP 200)"
    }
}

private String _envFromNamespace(String namespace) {
    if (namespace.contains('prod'))    return 'production'
    if (namespace.contains('staging')) return 'staging'
    if (namespace.contains('dev'))     return 'development'
    return namespace
}
