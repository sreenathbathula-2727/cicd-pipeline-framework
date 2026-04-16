#!/usr/bin/env groovy
/**
 * notifySlack — Global Pipeline Library step
 *
 * Sends a formatted Slack notification with build/deploy context.
 * Requires the Slack Notification Plugin and a 'slack-webhook-url' credential.
 *
 * Usage:
 *   notifySlack(
 *     channel:  '#devops-alerts',     // optional, uses SLACK_CHANNEL env var
 *     message:  'Custom message',     // optional, auto-generated if omitted
 *     color:    'good|warning|danger', // default: derived from build status
 *     fields:   [['Service', 'order-service'], ['Version', 'v1.2.3']]
 *   )
 */

def call(Map config = [:]) {
    String channel  = config.channel ?: env.SLACK_CHANNEL ?: '#devops-alerts'
    String color    = config.color   ?: _colorFromStatus(currentBuild.currentResult)
    String message  = config.message ?: _buildDefaultMessage()
    List fields     = config.fields  ?: []

    String jobUrl   = "${env.JENKINS_URL}blue/organizations/jenkins/${env.JOB_NAME}/detail/${env.JOB_NAME}/${env.BUILD_NUMBER}/pipeline"
    String gitSha   = sh(script: 'git rev-parse --short HEAD 2>/dev/null || echo "unknown"', returnStdout: true).trim()
    String author   = sh(script: 'git log -1 --format="%an" 2>/dev/null || echo "unknown"', returnStdout: true).trim()

    // Build Slack attachment payload
    def attachment = [
        color:    color,
        fallback: message,
        text:     message,
        fields:   [
            [title: 'Job',    value: env.JOB_NAME,     short: true],
            [title: 'Build',  value: "#${env.BUILD_NUMBER}", short: true],
            [title: 'Branch', value: env.BRANCH_NAME ?: 'N/A', short: true],
            [title: 'Commit', value: gitSha,             short: true],
            [title: 'Author', value: author,             short: true],
            [title: 'Status', value: currentBuild.currentResult, short: true],
        ] + fields.collect { f -> [title: f[0], value: f[1], short: true] },
        actions: [
            [type: 'button', text: 'View Build', url: jobUrl],
        ],
        footer:   "Jenkins CI/CD",
        ts:       (System.currentTimeMillis() / 1000).toLong()
    ]

    withCredentials([string(credentialsId: 'slack-webhook-url', variable: 'SLACK_URL')]) {
        def payload = groovy.json.JsonOutput.toJson([
            channel:     channel,
            username:    'Jenkins',
            icon_emoji:  ':jenkins:',
            attachments: [attachment]
        ])

        sh """
            curl -sf -X POST \\
                -H 'Content-type: application/json' \\
                --data '${payload.replace("'", "'\\''")}' \\
                "\${SLACK_URL}"
        """
    }
}

private String _colorFromStatus(String status) {
    switch (status) {
        case 'SUCCESS':  return 'good'
        case 'UNSTABLE': return 'warning'
        case 'FAILURE':  return 'danger'
        default:         return '#808080'
    }
}

private String _buildDefaultMessage() {
    String emoji = currentBuild.currentResult == 'SUCCESS' ? ':white_check_mark:' :
                   currentBuild.currentResult == 'FAILURE' ? ':x:' : ':warning:'
    return "${emoji} *${env.JOB_NAME}* #${env.BUILD_NUMBER} — ${currentBuild.currentResult}"
}
