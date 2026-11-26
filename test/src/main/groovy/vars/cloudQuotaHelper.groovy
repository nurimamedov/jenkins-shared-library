import groovy.json.JsonSlurperClassic

class cloudQuotaHelper {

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
}
