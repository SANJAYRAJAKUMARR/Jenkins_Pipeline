// ─────────────────────────────────────────────────────────────────────────────
// Mendix CI/CD Jenkins Pipeline
// APIs used:
//   - App Repository API (MxToken auth) → get commits by revision
//   - Build API (ApiKey auth)            → create & poll package
//   - Deploy API v1 (ApiKey auth)        → stop / transport / start environment
// ─────────────────────────────────────────────────────────────────────────────

pipeline {
    agent any

    parameters {
        string(
            name: 'REVISION_ID',
            defaultValue: '',
            description: 'Enter the Team Server revision/commit ID to build'
        )
        choice(
            name: 'ENVIRONMENT',
            choices: ['Acceptance', 'Production', 'Test'],
            description: 'Target Mendix Cloud environment'
        )
        string(
            name: 'VERSION',
            defaultValue: '1.0.0',
            description: 'Package version tag (e.g. 1.0.5)'
        )
    }

    environment {
        APP_SUBDOMAIN      = ''            // e.g. 'testapp' from testapp.mendixcloud.com
        TEAM_SERVER_ID     = ''         // EmployeeHub from git.api.mendix.com/<ID>.git
        BRANCH             = 'main'                                         // branch to validate revision against
        REPO_API_BASE   = 'https://repository.api.mendix.com/v1'
        DEPLOY_API_BASE = 'https://deploy.mendix.com/api/1'
    }

    stages {

        // ── STAGE 0: Validate Input ───────────────────────────────────────────
        stage('Validate Input') {
            steps {
                script {
                    if (!params.REVISION_ID?.trim()) {
                        error('REVISION_ID is required. Please enter a valid revision/commit ID.')
                    }
                    echo "Revision   : ${params.REVISION_ID}"
                    echo "Environment: ${params.ENVIRONMENT}"
                    echo "Version    : ${params.VERSION}"
                }
            }
        }

        // ── STAGE 1: Environment Check ────────────────────────────────────────
        stage('Environment Check') {
            steps {
                bat 'curl --version'
            }
        }

        // ── STAGE 2: Validate Revision ────────────────────────────────────────
        stage('Validate Revision') {
            steps {
                script {
                    withCredentials([string(credentialsId: 'mendix-pat', variable: 'PAT_TOKEN')]) {

                        // Write response to a temp file (Windows bat doesn't support command substitution well)
                        bat """
                            curl -s -X GET ^
                                "%REPO_API_BASE%/repositories/%TEAM_SERVER_ID%/branches/%BRANCH%/commits?limit=100" ^
                                -H "Authorization: MxToken %PAT_TOKEN%" ^
                                -H "Content-Type: application/json" ^
                                -o commits.json
                        """

                        def commitsRaw = readFile('commits.json').trim()
                        echo "Commits Response: ${commitsRaw}"

                        def commitsJson = readJSON text: commitsRaw
                        def matchedCommit = commitsJson.items.find { it.id == params.REVISION_ID }

                        if (!matchedCommit) {
                            error("Revision ${params.REVISION_ID} not found in branch '${BRANCH}'. Please check the revision ID.")
                        }

                        echo "Revision validated : ${matchedCommit.id}"
                        echo "Commit message     : ${matchedCommit.message}"
                        echo "Committed by       : ${matchedCommit.author.email}"
                        env.COMMIT_MESSAGE = matchedCommit.message
                    }
                }
            }
        }

        // ── STAGE 3: Create Package ───────────────────────────────────────────
        stage('Create Package') {
            steps {
                script {
                    withCredentials([
                        string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                        string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
                    ]) {
                        // Write request body to a file to avoid Windows quoting issues
                        def requestBody = """{"Branch":"${BRANCH}","Revision":"${params.REVISION_ID}","Version":"${params.VERSION}","Description":"${env.COMMIT_MESSAGE}"}"""
                        writeFile file: 'package_request.json', text: requestBody

                        bat """
                            curl -s -X POST ^
                                "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/packages" ^
                                -H "Mendix-Username: %MX_USER%" ^
                                -H "Mendix-ApiKey: %MX_APIKEY%" ^
                                -H "Content-Type: application/json" ^
                                -d @package_request.json ^
                                -o package_response.json
                        """

                        def createRaw = readFile('package_response.json').trim()
                        echo "Create Package Response: ${createRaw}"

                        def createJson = readJSON text: createRaw
                        env.PACKAGE_ID = createJson.PackageId
                        echo "Package ID: ${env.PACKAGE_ID}"
                    }
                }
            }
        }

        // ── STAGE 4: Wait for Package Build ──────────────────────────────────
        stage('Wait for Package Build') {
            steps {
                script {
                    withCredentials([
                        string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                        string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
                    ]) {
                        def maxRetries = 30
                        def attempt = 0
                        def packageStatus = ''

                        while (packageStatus != 'Succeeded' && attempt < maxRetries) {
                            sleep(time: 30, unit: 'SECONDS')
                            attempt++

                            bat """
                                curl -s -X GET ^
                                    "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/packages/%PACKAGE_ID%" ^
                                    -H "Mendix-Username: %MX_USER%" ^
                                    -H "Mendix-ApiKey: %MX_APIKEY%" ^
                                    -H "Content-Type: application/json" ^
                                    -o package_status.json
                            """

                            def statusRaw = readFile('package_status.json').trim()
                            def statusJson = readJSON text: statusRaw
                            packageStatus = statusJson.Status
                            echo "Package Status: ${packageStatus} (attempt ${attempt}/${maxRetries})"

                            if (packageStatus == 'Failed') {
                                error("Package build FAILED for revision ${params.REVISION_ID}.")
                            }
                        }

                        if (packageStatus != 'Succeeded') {
                            error("Package build timed out after ${maxRetries} attempts.")
                        }
                        echo "Package build succeeded!"
                    }
                }
            }
        }

        // ── STAGE 5: Check Environment Status ────────────────────────────────
        stage('Check Environment Status') {
            steps {
                script {
                    withCredentials([
                        string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                        string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
                    ]) {
                        bat """
                            curl -s -X GET ^
                                "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/environments/%ENVIRONMENT%" ^
                                -H "Mendix-Username: %MX_USER%" ^
                                -H "Mendix-ApiKey: %MX_APIKEY%" ^
                                -H "Content-Type: application/json" ^
                                -o env_status.json
                        """

                        def envRaw = readFile('env_status.json').trim()
                        echo "Environment Response: ${envRaw}"

                        def envJson = readJSON text: envRaw
                        env.ENV_STATUS = envJson.Status
                        echo "Environment '${params.ENVIRONMENT}' is currently: ${env.ENV_STATUS}"
                        echo "Running version: ${envJson.ModelVersion}"
                    }
                }
            }
        }

        // ── STAGE 6: Stop Environment (only if Running) ───────────────────────
        stage('Stop Environment') {
            when {
                expression { env.ENV_STATUS == 'Running' }
            }
            steps {
                script {
                    withCredentials([
                        string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                        string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
                    ]) {
                        bat """
                            curl -s -X POST ^
                                "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/environments/%ENVIRONMENT%/stop" ^
                                -H "Mendix-Username: %MX_USER%" ^
                                -H "Mendix-ApiKey: %MX_APIKEY%" ^
                                -H "Content-Type: application/json"
                        """
                        sleep(time: 30, unit: 'SECONDS')
                        echo "Environment stopped."
                    }
                }
            }
        }

        // ── STAGE 7: Transport Package ────────────────────────────────────────
        stage('Transport Package') {
            steps {
                script {
                    withCredentials([
                        string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                        string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
                    ]) {
                        def transportBody = """{"PackageId":"${env.PACKAGE_ID}"}"""
                        writeFile file: 'transport_request.json', text: transportBody

                        bat """
                            curl -s -X POST ^
                                "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/environments/%ENVIRONMENT%/transport" ^
                                -H "Mendix-Username: %MX_USER%" ^
                                -H "Mendix-ApiKey: %MX_APIKEY%" ^
                                -H "Content-Type: application/json" ^
                                -d @transport_request.json ^
                                -o transport_response.json
                        """

                        def transportRaw = readFile('transport_response.json').trim()
                        echo "Transport Response: ${transportRaw}"
                        echo "Package transported successfully."
                    }
                }
            }
        }

        // ── STAGE 8: Start Environment ────────────────────────────────────────
        stage('Start Environment') {
    steps {
        script {
            withCredentials([
                string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
            ]) {
                // Write body to file — avoids Windows quote escaping issue
                writeFile file: 'start_request.json', text: '{"AutoSyncDb": true}'

                bat """
                    curl -s -X POST ^
                        "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/environments/%ENVIRONMENT%/start" ^
                        -H "Mendix-Username: %MX_USER%" ^
                        -H "Mendix-ApiKey: %MX_APIKEY%" ^
                        -H "Content-Type: application/json" ^
                        -d @start_request.json ^
                        -o start_response.json
                """

                def startRaw = readFile('start_response.json').trim()
                echo "Start Response: ${startRaw}"

                def startJson = readJSON text: startRaw

                if (startJson.error) {
                    error("Start Environment failed: ${startRaw}")
                }

                env.START_JOB_ID = startJson.JobId
                echo "Start Job ID: ${env.START_JOB_ID}"
            }
        }
    }
}
        // ── STAGE 9: Wait for Environment Start ──────────────────────────────
        stage('Wait for Environment Start') {
            steps {
                script {
                    withCredentials([
                        string(credentialsId: 'mendix-username', variable: 'MX_USER'),
                        string(credentialsId: 'mendix-apikey',   variable: 'MX_APIKEY')
                    ]) {
                        def maxRetries = 80
                        def attempt = 0
                        def startStatus = ''

                        while (startStatus != 'Started' && attempt < maxRetries) {
                            sleep(time: 15, unit: 'SECONDS')
                            attempt++

                            bat """
                                curl -s -X GET ^
                                    "%DEPLOY_API_BASE%/apps/%APP_SUBDOMAIN%/environments/%ENVIRONMENT%/start/%START_JOB_ID%" ^
                                    -H "Mendix-Username: %MX_USER%" ^
                                    -H "Mendix-ApiKey: %MX_APIKEY%" ^
                                    -H "Content-Type: application/json" ^
                                    -o start_status.json
                            """

                            def jobRaw = readFile('start_status.json').trim()
                            def jobJson = readJSON text: jobRaw
                            startStatus = jobJson.Status
                            echo "Start Status: ${startStatus} (attempt ${attempt}/${maxRetries})"
                        }

                        if (startStatus != 'Started') {
                            error("Environment failed to start after ${maxRetries} attempts.")
                        }
                        echo "Environment is now Running!"
                    }
                }
            }
        }
    }

    post {
        success {
            echo "Deployment complete! App: ${APP_SUBDOMAIN} | Env: ${params.ENVIRONMENT} | Revision: ${params.REVISION_ID}"
        }
        failure {
            echo "Deployment failed. Check the stage logs above for details."
        }
        always {
            // Clean up temp files
            bat 'del /f /q commits.json package_request.json package_response.json package_status.json env_status.json transport_request.json transport_response.json start_response.json start_status.json 2>nul || exit 0'
        }
    }
}
