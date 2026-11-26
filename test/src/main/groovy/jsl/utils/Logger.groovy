package jsl.utils

class Logger {
    Logger() {}
    Logger(script) {}

    static Logger getLogger(Class clazz) {
        return new Logger()
    }

    void debug(String msg) { println "DEBUG: ${msg}" }
    void info(String msg) { println "INFO: ${msg}" }
    void warn(String msg) { println "WARN: ${msg}" }
    void error(String msg) { println "ERROR: ${msg}" }
    void log(LogLevel level, String msg) { println "${level}: ${msg}" }
}
