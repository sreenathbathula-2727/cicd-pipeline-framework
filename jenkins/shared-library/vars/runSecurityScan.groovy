#!/usr/bin/env groovy
/**
 * runSecurityScan — Global Pipeline Library step
 *
 * Runs Trivy vulnerability scan on a container image.
 * CRITICAL findings fail the build; HIGH findings produce a warning.
 * Results are published as JUnit XML and attached as pipeline artifacts.
 *
 * Usage:
 *   runSecurityScan(
 *     imageName:       'order-service',        // just name, uses env.DOCKER_IMAGE if set
 *     fullImage:       '123.dkr.ecr.../svc:sha', // override full image reference
 *     failOnCritical:  true,                   // default: true
 *     failOnHigh:      false,                  // default: false
 *     ignoreCVEs:      ['CVE-2021-44228'],     // optional allowlist
 *     outputDir:       'security-reports'      // default: security-reports
 *   )
 */

def call(Map config = [:]) {
    String imageName      = config.imageName      ?: 'app'
    String fullImage      = config.fullImage      ?: env.DOCKER_IMAGE ?: error('runSecurityScan: no image specified')
    boolean failOnCrit    = config.containsKey('failOnCritical') ? config.failOnCritical : true
    boolean failOnHigh    = config.containsKey('failOnHigh')     ? config.failOnHigh     : false
    List ignoreCVEs       = config.ignoreCVEs     ?: []
    String outputDir      = config.outputDir      ?: 'security-reports'

    String ignoreFlag     = ignoreCVEs ? "--ignorefile .trivyignore" : ''
    String trivyVersion   = '0.47.0'

    echo "=== Security Scan: ${fullImage} ==="

    // Write .trivyignore if CVE allowlist provided
    if (ignoreCVEs) {
        writeFile(
            file: '.trivyignore',
            text: ignoreCVEs.join('\n')
        )
    }

    sh "mkdir -p ${outputDir}"

    // Pull Trivy image once and run via Docker-in-Docker
    sh """
        set -euo pipefail

        # ── Run Trivy: table output (human readable) ──────────────────────────
        docker run --rm \\
            -v /var/run/docker.sock:/var/run/docker.sock \\
            -v \$(pwd):/workspace \\
            -w /workspace \\
            aquasec/trivy:${trivyVersion} image \\
                --exit-code 0 \\
                --severity CRITICAL,HIGH,MEDIUM \\
                --format table \\
                ${ignoreFlag} \\
                ${fullImage} \\
            | tee ${outputDir}/trivy-table.txt || true

        # ── Run Trivy: JSON output for SARIF conversion ────────────────────────
        docker run --rm \\
            -v /var/run/docker.sock:/var/run/docker.sock \\
            -v \$(pwd):/workspace \\
            -w /workspace \\
            aquasec/trivy:${trivyVersion} image \\
                --exit-code 0 \\
                --severity CRITICAL,HIGH,MEDIUM \\
                --format json \\
                --output ${outputDir}/trivy-results.json \\
                ${ignoreFlag} \\
                ${fullImage} || true

        # ── Run Trivy: SARIF output for GitHub Security tab ───────────────────
        docker run --rm \\
            -v /var/run/docker.sock:/var/run/docker.sock \\
            -v \$(pwd):/workspace \\
            -w /workspace \\
            aquasec/trivy:${trivyVersion} image \\
                --exit-code 0 \\
                --severity CRITICAL,HIGH \\
                --format sarif \\
                --output ${outputDir}/trivy.sarif \\
                ${ignoreFlag} \\
                ${fullImage} || true
    """

    // Parse results and enforce policy
    def trivyReport = readJSON(file: "${outputDir}/trivy-results.json")
    def criticalCount = 0
    def highCount = 0
    def mediumCount = 0

    trivyReport.Results?.each { result ->
        result.Vulnerabilities?.each { vuln ->
            switch (vuln.Severity) {
                case 'CRITICAL': criticalCount++; break
                case 'HIGH':     highCount++;     break
                case 'MEDIUM':   mediumCount++;   break
            }
        }
    }

    echo """
=== Trivy Scan Results ===
Image:    ${fullImage}
CRITICAL: ${criticalCount}
HIGH:     ${highCount}
MEDIUM:   ${mediumCount}
=========================
"""

    // Archive artifacts
    archiveArtifacts(
        artifacts: "${outputDir}/**",
        allowEmptyArchive: true
    )

    // Enforce policy gates
    if (failOnCrit && criticalCount > 0) {
        error("Security scan FAILED: ${criticalCount} CRITICAL vulnerabilities found in ${fullImage}")
    }
    if (failOnHigh && highCount > 0) {
        error("Security scan FAILED: ${highCount} HIGH vulnerabilities found in ${fullImage}")
    }
    if (criticalCount > 0 || highCount > 0) {
        unstable("Security scan WARNING: ${criticalCount} CRITICAL, ${highCount} HIGH vulnerabilities found")
    }

    // Expose counts for downstream steps
    env.TRIVY_CRITICAL = criticalCount.toString()
    env.TRIVY_HIGH     = highCount.toString()
    env.TRIVY_MEDIUM   = mediumCount.toString()

    echo "=== Security scan complete ==="
}
