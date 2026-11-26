def deleteManifest(Map config) {
    def registryUrl = config.get('registryUrl')
    def imageName = config.get('imageName')
    def tag = config.get('tag')
    def credentialsId = config.get('credentialsId')

    if (!registryUrl || !imageName || !tag || !credentialsId) {
        error "dockerRegistryHelper: Missing required arguments (registryUrl, imageName, tag, credentialsId)"
    }

    def manifestUrl = "https://${registryUrl}/v2/${imageName}/manifests/${tag}"
    
    // 1. Get Digest
    // We utilize curl to fetch headers. We filter for Docker-Content-Digest.
    // Parsing is done in Grep/Awk here to keep the boundary simple, 
    // BUT we encapsulate it so the main pipeline is clean.
    // Using Groovy string interpolation for clarity.
    
    def digestCmd = """
        curl -sS -I \
        -u \$${credentialsId}_USR:\$${credentialsId}_PSW \
        -H "Accept: application/vnd.docker.distribution.manifest.v2+json" \
        -H "Accept: application/vnd.docker.distribution.manifest.list.v2+json" \
        "${manifestUrl}" \
        | grep -i "Docker-Content-Digest" | awk '{print \$2}' | tr -d '\\r'
    """

    def digest = ""
    withCredentials([usernamePassword(credentialsId: credentialsId, usernameVariable: "${credentialsId}_USR", passwordVariable: "${credentialsId}_PSW")]) {
        digest = sh(script: digestCmd, returnStdout: true).trim()
    }

    if (!digest) {
        echo "dockerRegistryHelper: No existing manifest found for ${imageName}:${tag}. Skipping deletion."
        return
    }

    echo "dockerRegistryHelper: Found digest ${digest} for ${imageName}:${tag}. Deleting..."

    // 2. Delete Manifest by Digest
    def deleteUrl = "https://${registryUrl}/v2/${imageName}/manifests/${digest}"
    def deleteCmd = """
        curl -sS -o /dev/null -w "%{http_code}" \
        -u \$${credentialsId}_USR:\$${credentialsId}_PSW \
        -X DELETE \
        "${deleteUrl}"
    """

    def status = ""
    withCredentials([usernamePassword(credentialsId: credentialsId, usernameVariable: "${credentialsId}_USR", passwordVariable: "${credentialsId}_PSW")]) {
        status = sh(script: deleteCmd, returnStdout: true).trim()
    }

    if (status == "202" || status == "200") {
        echo "dockerRegistryHelper: Successfully deleted manifest. HTTP ${status}"
    } else {
        // We warn but don't fail the build, as this is a cleanup step
        echo "dockerRegistryHelper: WARNING - Failed to delete manifest. HTTP ${status}"
    }
}
