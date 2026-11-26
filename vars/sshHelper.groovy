@groovy.transform.Field
def version = '1.1'

import jsl.utils.Logger

/**
 * Executes a command on a remote host via SSH with retry logic.
 */
def command(script, Map args) {
    def remote = args.remote
    def cmd = args.command
    def retries = args.retries ?: 3
    def logger = new Logger(script)

    script.retry(retries) {
        try {
            logger.info("SSH Executing on ${remote.host}: ${cmd}")
            script.sshCommand remote: remote, command: cmd
        } catch (e) {
            logger.error("SSH Command failed. Retrying... Error: ${e.message}")
            throw e
        }
    }
}

/**
 * Uploads a file to a remote host via SSH with retry logic.
 */
def put(script, Map args) {
    def remote = args.remote
    def src = args.from
    def dest = args.into
    def retries = args.retries ?: 3
    def logger = new Logger(script)

    script.retry(retries) {
        try {
            logger.info("SSH Uploading ${src} -> ${remote.host}:${dest}")
            script.sshPut remote: remote, from: src, into: dest
        } catch (e) {
            logger.error("SSH Put failed. Retrying... Error: ${e.message}")
            throw e
        }
    }
}

/**
 * Downloads a file from a remote host via SSH with retry logic.
 * Args:
 *   remote: remote config
 *   from: remote path
 *   into: local path
 *   retries: optional, default 3
 */
def get(script, Map args) {
    def remote = args.remote
    def src = args.from
    def dest = args.into
    def retries = args.retries ?: 3
    def logger = new Logger(script)

    script.retry(retries) {
        try {
            logger.info("SSH Downloading ${remote.host}:${src} -> ${dest}")
            script.sshGet remote: remote, from: src, into: dest, override: true
        } catch (e) {
            logger.error("SSH Get failed. Retrying... Error: ${e.message}")
            throw e
        }
    }
}

/**
 * Checks if a file or directory exists on the remote host.
 * Returns true if exists, false otherwise.
 * Args:
 *   remote: remote config
 *   path: remote path to check
 *   retries: optional, default 3
 */
def exists(script, Map args) {
    def remote = args.remote
    def path = args.path
    def retries = args.retries ?: 3
    def logger = new Logger(script)
    def exists = false

    script.retry(retries) {
        try {
            logger.info("SSH Checking existence on ${remote.host}: ${path}")
            // -e check for file existence (file or directory)
            // returnStatus: true prevents failure exception, allows us to check exit code
            def status = script.sshCommand remote: remote, command: "[ -e '${path}' ]", returnStatus: true
            exists = (status == 0)
            logger.info("SSH Path '${path}' exists: ${exists}")
        } catch (e) {
            logger.error("SSH Exists check failed. Retrying... Error: ${e.message}")
            throw e
        }
    }
    return exists
}
