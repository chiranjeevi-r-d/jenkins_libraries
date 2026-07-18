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
