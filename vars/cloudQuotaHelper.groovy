import groovy.json.JsonSlurperClassic

@groovy.transform.Field
def version = '1.0'

int parsePositiveInt(def value, int defaultValue = 0) {
    if (value == null || value.toString().trim() == '') {
        return defaultValue
    }
    def normalized = value.toString().trim()
    if (normalized.startsWith('-')) {
        return 0
    }
    def matcher = (normalized =~ /^(\d+)(?:\.\d+)?$/)
    return matcher.matches() ? matcher.group(1).toInteger() : defaultValue
}

Map normalizeQuotas(def payload) {
    Map quotas = [:]
    if (payload instanceof List) {
        payload.each { item ->
            def name = (item?.name ?: '').toString().trim().toLowerCase()
            if (name) {
                quotas[name] = item
            }
        }
    } else if (payload instanceof Map) {
        if (payload.quotas instanceof List) {
            return normalizeQuotas(payload.quotas)
        }
        payload.each { key, value ->
            quotas[key.toString().trim().toLowerCase()] = value
        }
    }

    return [
        availableVcpus   : parsePositiveInt(quotas.vcpus?.available ?: quotas.cores?.available, 0),
        availableRamGb   : parsePositiveInt(quotas.ram?.available ?: quotas.memory?.available, 0),
        availableVolumeGb: parsePositiveInt(quotas.storage?.available ?: quotas.volume?.available ?: quotas.volumes?.available, 0),
        raw              : payload
    ]
}

Map parseQuotasJson(String text) {
    def payload = new JsonSlurperClassic().parseText(text ?: '[]')
    return normalizeQuotas(payload)
}

List normalizeUsageInstances(def payload) {
    if (payload instanceof List) {
        return payload.findAll { it instanceof Map }.collect { it as Map }
    }
    if (payload instanceof Map) {
        for (key in ['instances', 'resources', 'stands', 'usage', 'items']) {
            if (payload[key] instanceof List) {
                return normalizeUsageInstances(payload[key])
            }
        }
    }
    return []
}

List parseUsageInstancesJson(String text) {
    def payload = new JsonSlurperClassic().parseText(text ?: '[]')
    return normalizeUsageInstances(payload)
}

String shellSingleQuote(String value) {
    return "'" + (value ?: '').replace("'", "'\"'\"'") + "'"
}

Map getAvailableCapacity(script) {
    def dirName = ".cloudcli-quota-${UUID.randomUUID().toString()}"
    try {
        return script.dir(dirName) {
            script.sh(script: 'rm -rf clouds.yml', returnStatus: true)
            def cloudcli = script.cloudcliHelper('alpha_tech_user_username_with_password', 'vp_ci', 'cloud')
            if (!script.fileExists('clouds.yml') && cloudcli?.metaClass?.respondsTo(cloudcli, 'init')) {
                cloudcli.init()
            }
            if (!script.fileExists('clouds.yml')) {
                throw new IllegalStateException('clouds.yml was not created by cloudcliHelper')
            }

            def cwd = script.pwd()
            def command = 'cloud --cloud openstack quotas -f json'
            String output = ''
            script.docker.withRegistry('https://docker.example.com', 'alpha_tech_user_username_with_password') {
                output = script.sh(
                    label: 'read cloud quotas',
                    returnStdout: true,
                    script: "docker run --rm -u \$(id -u):\$(id -g) -v ${shellSingleQuote("${cwd}/clouds.yml")}:/cloudcli/clouds.yml -w /cloudcli docker.example.com/shared/cin/cloudcli sh -lc ${shellSingleQuote(command)}"
                ).trim()
            }

            def capacity = parseQuotasJson(output)
            capacity.source = 'cloud_quotas'
            return capacity
        }
    } catch (Exception e) {
        script.echo "Warm VM pool: live cloud quota probe failed; falling back to configured capacity only. ${e.class.simpleName}: ${e.message}"
        return [availableVcpus: 0, availableRamGb: 0, availableVolumeGb: 0, source: 'unavailable']
    } finally {
        try {
            script.sh(script: "rm -rf ${shellSingleQuote(dirName)}", returnStatus: true)
        } catch (Exception ignored) {
            // Best-effort workspace cleanup only.
        }
    }
}

Map getUsageInstances(script) {
    def dirName = ".cloudcli-usage-${UUID.randomUUID().toString()}"
    try {
        return script.dir(dirName) {
            script.sh(script: 'rm -rf clouds.yml', returnStatus: true)
            def cloudcli = script.cloudcliHelper('alpha_tech_user_username_with_password', 'vp_ci', 'cloud')
            if (!script.fileExists('clouds.yml') && cloudcli?.metaClass?.respondsTo(cloudcli, 'init')) {
                cloudcli.init()
            }
            if (!script.fileExists('clouds.yml')) {
                throw new IllegalStateException('clouds.yml was not created by cloudcliHelper')
            }

            def cwd = script.pwd()
            def command = 'cloud --cloud openstack usage --all -f json'
            String output = ''
            script.docker.withRegistry('https://docker.example.com', 'alpha_tech_user_username_with_password') {
                output = script.sh(
                    label: 'read cloud usage inventory',
                    returnStdout: true,
                    script: "docker run --rm -u \$(id -u):\$(id -g) -v ${shellSingleQuote("${cwd}/clouds.yml")}:/cloudcli/clouds.yml -w /cloudcli docker.example.com/shared/cin/cloudcli sh -lc ${shellSingleQuote(command)}"
                ).trim()
            }

            return [instances: parseUsageInstancesJson(output), source: 'cloud_usage']
        }
    } catch (Exception e) {
        script.echo "Capacity telemetry: cloud usage inventory probe failed; Layer C snapshot will skip holders. ${e.class.simpleName}: ${e.message}"
        return [instances: [], source: 'unavailable']
    } finally {
        try {
            script.sh(script: "rm -rf ${shellSingleQuote(dirName)}", returnStatus: true)
        } catch (Exception ignored) {
            // Best-effort workspace cleanup only.
        }
    }
}

return this
