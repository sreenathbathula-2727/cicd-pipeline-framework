#!/usr/bin/env groovy
/**
 * runSonarQube — Global Pipeline Library step
 *
 * Submits code to SonarQube for static analysis and blocks the pipeline
 * until the Quality Gate result is available.
 *
 * Requires:
 *   - SonarQube Scanner tool configured in Jenkins global tools
 *   - SonarQube server configured in Jenkins (name: 'SonarQube')
 *   - SONAR_TOKEN credential (Secret Text, id: 'sonar-token')
 *
 * Usage:
 *   runSonarQube(
 *     projectKey:    'order-service',
 *     projectName:   'Order Service',     // optional, defaults to projectKey
 *     sources:       'src',               // optional, default: .
 *     exclusions:    '**/test/**,**/__pycache__/**',
 *     qualityGate:   true,                // fail build if QG fails (default: true)
 *     coverageReport: 'coverage.xml',    // path to coverage report (optional)
 *     language:      'py'                // py, java, js, ts, go (optional)
 *   )
 */

def call(Map config = [:]) {
    String projectKey     = config.projectKey  ?: error('runSonarQube: projectKey is required')
    String projectName    = config.projectName ?: projectKey
    String sources        = config.sources     ?: '.'
    String exclusions     = config.exclusions  ?: '**/test/**,**/__pycache__/**,**/node_modules/**,**/*.min.js'
    boolean checkGate     = config.containsKey('qualityGate') ? config.qualityGate : true
    String coverageReport = config.coverageReport ?: ''
    String language       = config.language ?: ''

    String branchName     = env.BRANCH_NAME ?: 'unknown'
    String prNumber       = env.CHANGE_ID   ?: ''
    String gitSha         = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()

    echo "=== SonarQube Analysis: ${projectKey} ==="

    withCredentials([string(credentialsId: 'sonar-token', variable: 'SONAR_TOKEN')]) {
        withSonarQubeEnv('SonarQube') {
            def scannerArgs = [
                "-Dsonar.projectKey=${projectKey}",
                "-Dsonar.projectName='${projectName}'",
                "-Dsonar.sources=${sources}",
                "-Dsonar.exclusions=${exclusions}",
                "-Dsonar.scm.revision=${gitSha}",
                "-Dsonar.login=\${SONAR_TOKEN}",
            ]

            // Branch / PR analysis
            if (prNumber) {
                // PR decoration
                scannerArgs += [
                    "-Dsonar.pullrequest.key=${prNumber}",
                    "-Dsonar.pullrequest.branch=${env.CHANGE_BRANCH}",
                    "-Dsonar.pullrequest.base=${env.CHANGE_TARGET}",
                ]
            } else {
                scannerArgs += ["-Dsonar.branch.name=${branchName}"]
            }

            // Coverage report
            if (coverageReport) {
                String ext = coverageReport.split('\\.').last()
                switch (ext) {
                    case 'xml':
                        scannerArgs += ["-Dsonar.python.coverage.reportPaths=${coverageReport}"]
                        scannerArgs += ["-Dsonar.coverage.jacoco.xmlReportPaths=${coverageReport}"]
                        break
                    case 'lcov':
                        scannerArgs += ["-Dsonar.javascript.lcov.reportPaths=${coverageReport}"]
                        break
                }
            }

            // Language-specific test dirs
            if (language == 'java') {
                scannerArgs += [
                    '-Dsonar.java.binaries=target/classes',
                    '-Dsonar.java.test.binaries=target/test-classes',
                    '-Dsonar.java.libraries=target/dependency',
                ]
            } else if (language == 'py') {
                scannerArgs += [
                    '-Dsonar.python.version=3',
                    '-Dsonar.tests=tests',
                ]
            }

            def scanner = tool name: 'SonarScanner', type: 'hudson.plugins.sonar.SonarRunnerInstallation'
            sh """
                set -euo pipefail
                ${scanner}/bin/sonar-scanner \\
                    ${scannerArgs.join(' \\\n                    ')}
            """
        }
    }

    // Wait for Quality Gate
    if (checkGate) {
        echo "Waiting for SonarQube Quality Gate..."
        timeout(time: 10, unit: 'MINUTES') {
            def qg = waitForQualityGate(abortPipeline: false)
            echo "Quality Gate status: ${qg.status}"

            if (qg.status != 'OK') {
                // Post QG result as build description
                currentBuild.description = "SonarQube QG: ${qg.status}"
                error("SonarQube Quality Gate FAILED — status: ${qg.status}. Check ${env.SONAR_HOST_URL}/dashboard?id=${projectKey}")
            }
        }
    }

    echo "=== SonarQube analysis passed ==="
}
