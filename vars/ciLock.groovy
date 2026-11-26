import groovy.json.JsonOutput
import groovy.json.JsonSlurperClassic

/**
 * ciLock: mutual exclusion between Jenkins builds that works on jenkins.example.com.
 *
 * The controller has no Lockable Resources plugin, so a bare `lock` step fails the build
 * with "No such DSL method 'lock'". withLock() still prefers `lock` (ci.lock.backend=auto)
 * and otherwise falls back to a GitLab project variable: GitLab rejects creating a variable
 * whose key already exists, so the create call is the atomic acquire. The variable value
 * names the holder build and when it took the lease; a lease older than staleMinutes is
 * treated as abandoned (killed agent, controller restart) and broken by the next waiter.
 *
 * Usage: ciLock.withLock(script, [resource: 'shared-vm-lifetime-srv8-x...']) { ... }
 */

static String variableKey(String resource) {
    def raw = "CI_LOCK_${resource ?: 'unknown'}"
    return raw.toUpperCase().replaceAll('[^A-Z0-9_]', '_').replaceAll('_+', '_').take(240)
}

static boolean isStaleLock(Map holder, long nowMillis, int staleMinutes) {
    def ts = (holder?.timestamp ?: 0L) as long
    return ts > 0L && (nowMillis - ts) > (staleMinutes * 60000L)
}

// Only the missing step itself may trigger the fallback, never a failure inside the body.
static boolean isMissingLockStep(Throwable failure) {
    def message = failure?.message ?: ''
    if (failure instanceof NoSuchMethodError) {
        return message.contains("No such DSL method 'lock'")
    }
    return failure instanceof MissingMethodException && message.contains('.lock()')
}

def withLock(script, Map args, Closure body) {
    def resource = (args?.resource ?: '').toString().trim()
    if (!resource) {
        script.error('ciLock: resource is required')
    }
    def backend = (args.backend ?: _setting(script, 'ci.lock.backend', 'auto')).toString().trim().toLowerCase()
    if (!(backend in ['auto', 'lockable', 'gitlab'])) {
        script.error("ciLock: unsupported ci.lock.backend '${backend}' (expected auto, lockable or gitlab)")
    }
    if (backend != 'gitlab') {
        boolean entered = false
        try {
            return script.lock(resource: resource) {
                entered = true
                return body()
            }
        } catch (Throwable failure) {
            if (entered || backend == 'lockable' || !isMissingLockStep(failure)) {
                throw failure
            }
            script.echo "ciLock: lockable-resources is not installed; using GitLab variable lock for ${resource}."
        }
    }
    return withGitlabVariableLock(script, args + [resource: resource], body)
}

def withGitlabVariableLock(script, Map args, Closure body) {
    def lease = acquire(script, args)
    try {
        return body()
    } finally {
        release(script, lease)
    }
}

// Split form for a scope a closure cannot wrap, such as a whole declarative pipeline: take the
// lease in an early stage and hand it to release() from post { cleanup }. Always the GitLab
// backend, because the `lock` step only exists in block form. Returns a serializable lease.
def acquire(script, Map args) {
    def resource = (args?.resource ?: '').toString().trim()
    if (!resource) {
        script.error('ciLock: resource is required')
    }
    def key = (args.variableKey ?: variableKey(resource)).toString()
    def gitlab = [
        apiUrl      : _setting(script, 'gitlab.api_url', 'https://gitlab.example.com/api/v4').replaceAll('/+$', ''),
        projectId   : (args.projectId ?: _setting(script, 'ci.lock.gitlab.project_id',
                          _setting(script, 'gitlab.alpha_core.project_id', '1001'))).toString(),
        credentialId: (args.credentialId ?: _setting(script, 'ci.lock.gitlab.token_credential',
                          _setting(script, 'gitlab.alpha_core.token_credential', 'gitlab_alpha_token'))).toString()
    ]
    int waitSeconds = _intSetting(script, args.waitSeconds, 'ci.lock.wait_seconds', 900)
    int pollSeconds = Math.max(1, _intSetting(script, args.pollSeconds, 'ci.lock.poll_seconds', 10))
    int staleMinutes = _intSetting(script, args.staleMinutes, 'ci.lock.stale_minutes', 60)
    def token = UUID.randomUUID().toString()
    long deadline = System.currentTimeMillis() + waitSeconds * 1000L

    while (true) {
        def holder = JsonOutput.toJson([
            resource : resource,
            job      : script.env.JOB_NAME ?: '',
            build    : script.env.BUILD_NUMBER ?: '',
            buildUrl : script.env.BUILD_URL ?: '',
            timestamp: System.currentTimeMillis(),
            token    : token
        ])
        def created = _variableRequest(script, gitlab, 'POST', key, holder)
        if (created.status in [200, 201]) {
            script.echo "ciLock: acquired ${key} in GitLab project ${gitlab.projectId}."
            return [resource: resource, key: key, token: token, gitlab: gitlab]
        }
        if (!(created.status == 400 && created.body.contains('has already been taken'))) {
            script.error("ciLock: GitLab rejected lock variable ${key} (HTTP ${created.status}): ${created.body.take(300)}")
        }
        def current = _readHolder(script, gitlab, key)
        if (current.status != 200 && current.status != 404) {
            script.error("ciLock: cannot read lock variable ${key} (HTTP ${current.status}).")
        } else if (current.status == 200 && current.holder.token &&
                isStaleLock(current.holder, System.currentTimeMillis(), staleMinutes)) {
            script.echo "ciLock: breaking stale lease on ${key} taken by ${current.holder.buildUrl ?: 'an unknown build'}."
            _deleteIfHeldBy(script, gitlab, key, current.holder.token as String)
        } else if (System.currentTimeMillis() >= deadline) {
            script.error("ciLock: timed out after ${waitSeconds}s waiting for ${key}, held by " +
                "${current.holder?.buildUrl ?: 'an unknown build'}. If that build is gone, delete the " +
                "variable in GitLab project ${gitlab.projectId}.")
        } else if (current.status == 200) {
            script.echo "ciLock: ${key} is held by ${current.holder?.buildUrl ?: 'another build'}; retrying in ${pollSeconds}s."
            script.sleep(time: pollSeconds, unit: 'SECONDS')
        }
        // HTTP 404: the holder released between our create and read; retry the create.
    }
}

// Safe to call with a null lease (acquire failed) and more than once.
def release(script, Map lease) {
    if (lease?.key && lease?.token && lease?.gitlab) {
        _deleteIfHeldBy(script, lease.gitlab as Map, lease.key as String, lease.token as String)
    }
}

// Delete only our own lease: a lease broken as stale may already belong to another build.
private void _deleteIfHeldBy(script, Map gitlab, String key, String token) {
    def current = _readHolder(script, gitlab, key)
    if (current.status != 200) {
        return
    }
    if (!token || current.holder?.token != token) {
        script.echo "ciLock: ${key} now belongs to ${current.holder?.buildUrl ?: 'another build'}; leaving it in place."
        return
    }
    def deleted = _variableRequest(script, gitlab, 'DELETE', key)
    script.echo "ciLock: released ${key} (HTTP ${deleted.status})."
}

private Map _readHolder(script, Map gitlab, String key) {
    def response = _variableRequest(script, gitlab, 'GET', key)
    def result = [status: response.status, holder: [:]]
    if (response.status == 200 && response.body) {
        try {
            def variable = new JsonSlurperClassic().parseText(response.body)
            result.holder = new JsonSlurperClassic().parseText((variable?.value ?: '{}').toString()) ?: [:]
        } catch (Exception ignored) {
            result.holder = [:]
        }
    }
    return result
}

private Map _variableRequest(script, Map gitlab, String method, String key, String value = null) {
    def url = "${gitlab.apiUrl}/projects/${gitlab.projectId}/variables" + (method == 'POST' ? '' : "/${key}")
    def result = [status: 0, body: '']
    script.withCredentials([script.string(credentialsId: gitlab.credentialId, variable: 'CI_LOCK_GITLAB_TOKEN')]) {
        def request = [
            httpMode              : method,
            url                   : url,
            customHeaders         : [[name: 'PRIVATE-TOKEN', value: script.env.CI_LOCK_GITLAB_TOKEN, maskValue: true]],
            acceptType            : 'APPLICATION_JSON',
            validResponseCodes    : '100:599',
            quiet                 : true,
            consoleLogResponseBody: false
        ]
        if (method == 'POST') {
            request.contentType = 'APPLICATION_JSON'
            request.requestBody = JsonOutput.toJson([key: key, value: value, raw: true, masked: false, protected: false])
        }
        def response = script.httpRequest(request)
        result.status = (response.status ?: 0) as int
        result.body = (response.content ?: '').toString()
    }
    return result
}

private String _setting(script, String key, String defaultValue) {
    try {
        def value = script.configHelper.get(script, key, defaultValue)
        return (value == null || value.toString().trim() == '') ? defaultValue : value.toString().trim()
    } catch (Exception ignored) {
        return defaultValue
    }
}

private int _intSetting(script, def explicit, String key, int defaultValue) {
    def raw = explicit != null && explicit.toString().trim() ? explicit : _setting(script, key, defaultValue.toString())
    try {
        return raw.toString().trim() as int
    } catch (Exception ignored) {
        return defaultValue
    }
}

return this
