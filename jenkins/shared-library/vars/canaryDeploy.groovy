#!/usr/bin/env groovy
/**
 * canaryDeploy — Global Pipeline Library step
 *
 * Implements a canary deployment strategy by progressively shifting traffic
 * from stable to canary, checking error rate and latency at each step.
 * Automatically rolls back if thresholds are breached.
 *
 * Requires: kubectl, helm, and a Prometheus endpoint for metrics polling.
 *
 * Usage:
 *   canaryDeploy(
 *     service:            'order-service',
 *     namespace:          'production',
 *     image:              '123.ecr.../order-service:abc123',
 *     chartPath:          'helm/app-chart',
 *     valuesFile:         'helm/app-chart/values-prod.yaml',
 *     steps:              [10, 50, 100],        // traffic % at each step
 *     stepDurationMinutes: 5,                   // wait time at each step
 *     errorRateThreshold:  1.0,                 // max error% before abort
 *     latencyThreshold:    300,                 // max p99 ms before abort
 *     prometheusUrl:       'http://prometheus:9090',
 *     requireApproval:     [50, 100]            // steps needing manual approval
 *   )
 */

def call(Map config = [:]) {
    String service        = config.service        ?: error('canaryDeploy: service is required')
    String namespace      = config.namespace      ?: error('canaryDeploy: namespace is required')
    String image          = config.image          ?: env.DOCKER_IMAGE ?: error('canaryDeploy: image required')
    String chartPath      = config.chartPath      ?: 'helm/app-chart'
    String valuesFile     = config.valuesFile     ?: ''
    List<Integer> steps   = config.steps          ?: [10, 50, 100]
    int stepDuration      = config.stepDurationMinutes ?: 5
    double errorThreshold = config.errorRateThreshold  ?: 1.0
    int latencyThreshold  = config.latencyThreshold    ?: 300
    String prometheusUrl  = config.prometheusUrl  ?: 'http://prometheus:9090'
    List approvalSteps    = config.requireApproval ?: []

    String[] imageParts   = image.split(':')
    String imageRepo      = imageParts[0]
    String imageTag       = imageParts.length > 1 ? imageParts[1] : 'latest'
    String valuesFlag     = valuesFile ? "--values ${valuesFile}" : ''

    echo """
=== Canary Deployment ===
Service:   ${service}
Namespace: ${namespace}
Image:     ${image}
Steps:     ${steps}%
Step wait: ${stepDuration}m
Error SLO: < ${errorThreshold}%
Latency:   p99 < ${latencyThreshold}ms
"""

    // Snapshot current stable version for potential rollback
    String stableTag = sh(
        script: """
            kubectl get deployment ${service} -n ${namespace} \\
                -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null \\
                | grep -oP '(?<=:)[^@]+' || echo 'unknown'
        """,
        returnStdout: true
    ).trim()
    echo "Stable version: ${stableTag}"

    boolean deploymentSucceeded = false

    try {
        for (int i = 0; i < steps.size(); i++) {
            int weight = steps[i]
            echo "━━━ Canary step ${i+1}/${steps.size()}: ${weight}% traffic ━━━"

            // Manual approval gate for specified steps
            if (approvalSteps.contains(weight)) {
                timeout(time: 30, unit: 'MINUTES') {
                    input(message: "Approve canary at ${weight}% for ${service}?",
                          ok: "Promote to ${weight}%",
                          submitter: "deployers,sre-team")
                }
            }

            // Deploy canary at this traffic weight
            sh """
                set -euo pipefail
                helm upgrade --install ${service} ${chartPath} \\
                    --namespace ${namespace} \\
                    --set image.repository=${imageRepo} \\
                    --set image.tag=${imageTag} \\
                    --set canary.enabled=true \\
                    --set canary.weight=${weight} \\
                    ${valuesFlag} \\
                    --timeout 5m \\
                    --wait \\
                    --atomic \\
                    --cleanup-on-fail
            """

            echo "Canary at ${weight}% — monitoring for ${stepDuration} minutes..."
            sleep(time: stepDuration, unit: 'MINUTES')

            // Check health metrics from Prometheus
            def metrics = _queryMetrics(service, prometheusUrl)
            echo "Metrics: error_rate=${metrics.errorRate}% p99=${metrics.p99Latency}ms"

            if (metrics.errorRate > errorThreshold) {
                error("Canary abort: error rate ${metrics.errorRate}% exceeds threshold ${errorThreshold}%")
            }
            if (metrics.p99Latency > latencyThreshold) {
                error("Canary abort: p99 latency ${metrics.p99Latency}ms exceeds threshold ${latencyThreshold}ms")
            }

            echo "✓ Step ${weight}% healthy (error=${metrics.errorRate}%, p99=${metrics.p99Latency}ms)"
        }

        deploymentSucceeded = true
        echo "=== Canary deployment complete — ${service}:${imageTag} is now 100% stable ==="

    } catch (Exception e) {
        echo "=== CANARY ABORT: ${e.message} ==="
        echo "=== Rolling back to ${stableTag} ==="

        _rollbackCanary(service, namespace, chartPath, valuesFlag, imageRepo, stableTag)

        notifySlack(
            channel: '#devops-critical',
            color:   'danger',
            message: "Canary rollback triggered for *${service}* in ${namespace}. Reason: ${e.message}"
        )

        throw e
    }
}

// ── Private: query Prometheus for service health metrics ─────────────────────
private Map _queryMetrics(String service, String prometheusUrl) {
    // Error rate over last 2 minutes
    String errorRateQuery = URLEncoder.encode(
        "100 * sum(rate(http_requests_total{service=\"${service}\",status=~\"5..\"}[2m])) " +
        "/ sum(rate(http_requests_total{service=\"${service}\"}[2m]))",
        'UTF-8'
    )
    // p99 latency over last 2 minutes
    String latencyQuery   = URLEncoder.encode(
        "histogram_quantile(0.99, sum(rate(http_request_duration_seconds_bucket{service=\"${service}\"}[2m])) by (le)) * 1000",
        'UTF-8'
    )

    def errorResp = sh(
        script: "curl -sf '${prometheusUrl}/api/v1/query?query=${errorRateQuery}' | jq -r '.data.result[0].value[1] // \"0\"'",
        returnStdout: true
    ).trim()

    def latencyResp = sh(
        script: "curl -sf '${prometheusUrl}/api/v1/query?query=${latencyQuery}' | jq -r '.data.result[0].value[1] // \"0\"'",
        returnStdout: true
    ).trim()

    return [
        errorRate : (errorResp ?: '0').toDouble(),
        p99Latency: (latencyResp ?: '0').toDouble().toInteger()
    ]
}

// ── Private: rollback canary to stable version ────────────────────────────────
private void _rollbackCanary(String service, String ns, String chart, String valuesFlag, String repo, String stableTag) {
    sh """
        helm upgrade --install ${service} ${chart} \\
            --namespace ${ns} \\
            --set image.repository=${repo} \\
            --set image.tag=${stableTag} \\
            --set canary.enabled=false \\
            --set canary.weight=0 \\
            ${valuesFlag} \\
            --timeout 5m \\
            --wait \\
            --atomic || true
    """
    echo "Rolled back ${service} to ${stableTag}"
}
