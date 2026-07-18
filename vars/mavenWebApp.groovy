def isStageEnabled(String stageName, String stageList) {
    if (!stageList?.trim()) {
        return true
    }

    def requested = stageList.tokenize(',').collect { it.trim() }
    return requested.contains(stageName)
}

def checkout(Map cfg = [:]) {
    common.checkoutGit(
        branch: cfg.branch,
        url: cfg.url,
        credentialsId: cfg.credentialsId
    )
    stash name: cfg.stashName ?: 'source-code', includes: cfg.stashIncludes ?: '**/*'
}

def build(Map cfg = [:]) {
    unstash(cfg.stashName ?: 'source-code')
    common.mavenPackage(skipTests: cfg.skipTests == null ? true : cfg.skipTests)
}

def sonarAnalysis(Map cfg = [:]) {
    unstash(cfg.stashName ?: 'source-code')
    withSonarQubeEnv(cfg.sonarServer ?: 'SonarQube') {
        sh "mvn sonar:sonar -Dsonar.projectKey=${cfg.projectKey}"
    }
}

def qualityGate(Map cfg = [:]) {
    timeout(time: cfg.timeoutMinutes ?: 10, unit: 'MINUTES') {
        waitForQualityGate abortPipeline: cfg.abortPipeline == null ? true : cfg.abortPipeline
    }
}

def dockerBuild(Map cfg = [:]) {
    sh "docker build -t ${cfg.imageUri}:${cfg.imageTag} ."
}

def trivyScan(Map cfg = [:]) {
    sh "trivy image --severity HIGH,CRITICAL ${cfg.imageUri}:${cfg.imageTag}"
}

def pushDockerImage(Map cfg = [:]) {
    withCredentials([[
        $class: 'AmazonWebServicesCredentialsBinding',
        credentialsId: cfg.credentialsId
    ]]) {
        sh """
            aws ecr get-login-password --region ${cfg.awsRegion} | \
            docker login --username AWS --password-stdin ${cfg.imageUri}
            docker push ${cfg.imageUri}:${cfg.imageTag}
        """
    }
}

def helmPackage(Map cfg = [:]) {
    sh """
        helm dependency update ${cfg.chartPath}
        helm package ${cfg.chartPath}
    """
}

def pushHelmChart(Map cfg = [:]) {
    withCredentials([[
        $class: 'AmazonWebServicesCredentialsBinding',
        credentialsId: cfg.credentialsId
    ]]) {
        sh """
            aws ecr get-login-password --region ${cfg.awsRegion} | \
            helm registry login --username AWS --password-stdin ${cfg.helmRegistry}
            helm push ${cfg.chartFile} oci://${cfg.helmRegistry}
        """
    }
}

def deployToEks(Map cfg = [:]) {
    sh """
        aws eks update-kubeconfig --region ${cfg.awsRegion} --name ${cfg.eksCluster}
        helm upgrade --install ${cfg.releaseName} \
            oci://${cfg.helmRegistry} \
            --namespace ${cfg.namespace} --create-namespace \
            --set image.repository=${cfg.imageUri} \
            --set image.tag=${cfg.imageTag}
    """
}

def call(Map config = [:]) {
    def gitBranch = config.gitBranch ?: 'main'
    def environmentName = config.environment ?: 'dev'
    def stageList = config.stageList ?: 'Checkout,Build,SonarQube Analysis,Quality Gate,Docker Build,Trivy Scan,Push Docker Image,Helm Package,Push Helm Chart,Deploy to EKS'
    def awsRegion = config.awsRegion ?: 'ap-south-1'
    def awsAccountId = config.awsAccountId ?: '123456789012'
    def ecrRepo = config.ecrRepo ?: 'payment-app'
    def ecrUri = config.ecrUri ?: "${awsAccountId}.dkr.ecr.${awsRegion}.amazonaws.com/${ecrRepo}"
    def helmRepo = config.helmRepo ?: 'payment-charts'
    def eksCluster = config.eksCluster ?: 'prod-eks'
    def imageTag = config.imageTag ?: "${env.BUILD_NUMBER}"
    def emailTo = config.emailTo ?: 'devops-team@company.com'
    def gitUrl = config.gitUrl ?: 'https://github.com/company/payment-app.git'
    def credentialsId = config.credentialsId ?: 'git-creds'
    def awsCredsId = config.awsCredsId ?: 'aws-creds'
    def sonarServer = config.sonarServer ?: 'SonarQube'
    def projectKey = config.projectKey ?: 'payment-app'
    def chartPath = config.chartPath ?: 'helm/payment'
    def releaseName = config.releaseName ?: 'payment'
    def namespace = config.namespace ?: 'payment'

    pipeline {
        agent none

        tools {
            maven 'Maven-3.9.0'
            jdk 'JDK-21'
        }

        parameters {
            string(name: 'GIT_BRANCH', defaultValue: gitBranch, description: 'Git branch to build')
            choice(name: 'ENVIRONMENT', choices: ['dev', 'qa', 'uat', 'prod'], description: 'Deployment Environment')
            string(
                name: 'STAGE_LIST',
                defaultValue: stageList,
                description: 'Comma-separated list of stages to run'
            )
        }

        environment {
            AWS_REGION = awsRegion
            AWS_ACCOUNT_ID = awsAccountId
            ECR_REPO = ecrRepo
            ECR_URI = ecrUri
            HELM_REPO = helmRepo
            EKS_CLUSTER = eksCluster
            IMAGE_TAG = imageTag
            EMAIL_TO = emailTo
        }

        options {
            timestamps()
            disableConcurrentBuilds()
            timeout(time: 60, unit: 'MINUTES')
            buildDiscarder(logRotator(numToKeepStr: '10'))
        }

        stages {
            stage('Checkout') {
                when {
                    expression { isStageEnabled('Checkout', params.STAGE_LIST) }
                }
                agent { label 'build-agent' }
                steps {
                    script {
                        checkout(
                            branch: params.GIT_BRANCH,
                            url: gitUrl,
                            credentialsId: credentialsId
                        )
                    }
                }
            }

            stage('Build') {
                when {
                    expression { isStageEnabled('Build', params.STAGE_LIST) }
                }
                agent { label 'build-agent' }
                steps {
                    script {
                        build(skipTests: true)
                    }
                }
            }

            stage('SonarQube Analysis') {
                when {
                    expression { isStageEnabled('SonarQube Analysis', params.STAGE_LIST) }
                }
                agent { label 'build-agent' }
                steps {
                    script {
                        sonarAnalysis(
                            sonarServer: sonarServer,
                            projectKey: projectKey
                        )
                    }
                }
            }

            stage('Quality Gate') {
                when {
                    expression { isStageEnabled('Quality Gate', params.STAGE_LIST) }
                }
                agent { label 'sonar' }
                steps {
                    script {
                        qualityGate(timeoutMinutes: 10, abortPipeline: true)
                    }
                }
            }

            stage('Docker Build') {
                when {
                    expression { isStageEnabled('Docker Build', params.STAGE_LIST) }
                }
                agent { label 'docker-agent' }
                steps {
                    script {
                        dockerBuild(imageUri: env.ECR_URI, imageTag: env.IMAGE_TAG)
                    }
                }
            }

            stage('Trivy Scan') {
                when {
                    expression { isStageEnabled('Trivy Scan', params.STAGE_LIST) }
                }
                agent { label 'docker-agent' }
                steps {
                    script {
                        trivyScan(imageUri: env.ECR_URI, imageTag: env.IMAGE_TAG)
                    }
                }
            }

            stage('Push Docker Image') {
                when {
                    expression { isStageEnabled('Push Docker Image', params.STAGE_LIST) }
                }
                agent { label 'docker-agent' }
                steps {
                    script {
                        pushDockerImage(
                            credentialsId: awsCredsId,
                            awsRegion: env.AWS_REGION,
                            imageUri: env.ECR_URI,
                            imageTag: env.IMAGE_TAG
                        )
                    }
                }
            }

            stage('Helm Package') {
                when {
                    expression { isStageEnabled('Helm Package', params.STAGE_LIST) }
                }
                agent { label 'helm-agent' }
                steps {
                    script {
                        helmPackage(chartPath: chartPath)
                    }
                }
            }

            stage('Push Helm Chart') {
                when {
                    expression { isStageEnabled('Push Helm Chart', params.STAGE_LIST) }
                }
                agent { label 'helm-agent' }
                steps {
                    script {
                        pushHelmChart(
                            credentialsId: awsCredsId,
                            awsRegion: env.AWS_REGION,
                            helmRegistry: "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com",
                            chartFile: "${chartPath}-*.tgz"
                        )
                    }
                }
            }

            stage('Deploy to EKS') {
                when {
                    expression { isStageEnabled('Deploy to EKS', params.STAGE_LIST) }
                }
                agent { label 'deploy-agent' }
                steps {
                    script {
                        deployToEks(
                            awsRegion: env.AWS_REGION,
                            eksCluster: env.EKS_CLUSTER,
                            releaseName: releaseName,
                            helmRegistry: "${env.AWS_ACCOUNT_ID}.dkr.ecr.${env.AWS_REGION}.amazonaws.com/${helmRepo}",
                            namespace: namespace,
                            imageUri: env.ECR_URI,
                            imageTag: env.IMAGE_TAG
                        )
                    }
                }
            }
        }

        post {
            success {
                emailext(
                    subject: "SUCCESS: ${JOB_NAME}-${BUILD_NUMBER}",
                    body: """Build Successful
Job: ${JOB_NAME}
Build: ${BUILD_NUMBER}
Image: ${ECR_URI}:${IMAGE_TAG}""",
                    to: "${EMAIL_TO}"
                )
            }
            failure {
                emailext(
                    subject: "FAILED: ${JOB_NAME}-${BUILD_NUMBER}",
                    body: "Please check Jenkins logs",
                    to: "${EMAIL_TO}"
                )
            }
        }
    }
}
