# Groovy that compiles but breaks under Jenkins CPS and the script sandbox

Pipeline Groovy is rewritten into continuation-passing style (CPS) and checked by the script-security sandbox. Code that passes unit tests on plain Groovy can still fail on the controller, sometimes silently. Each item below cost a broken build in production.

## `List.unique { closure }` returns the closure results

Under CPS, `unique` and `sort` with a closure return what the closure returned, not the original elements. A list of maps quietly becomes a list of strings, and the failure appears later and elsewhere: `MissingPropertyException: No such field found: field java.lang.String …`. The log line that gives it away:

```
expected to call java.util.ArrayList.unique but wound up catching org.jenkinsci.plugins.workflow.cps.CpsClosure2.call
```

The bug can hide for months: an empty list never reaches the closure. Deduplicate with an explicit set instead:

```groovy
def seen = [] as Set
def distinct = items.findAll { item -> seen.add("${item.product} ${item.branch}".toString()) }
```

## GPath `'**'`, dynamic method names and `invokeMethod` are rejected by the sandbox

`node.'**'.findAll { … }`, `obj."$name"()` and `obj.invokeMethod(…)` all compile to `DefaultGroovyMethods.invokeMethod`, which the sandbox rejects with `RejectedAccessException`. If the call sits inside a `try`, the build stays green and the feature quietly falls back. Traverse explicitly:

```groovy
def cases = suite.testcase + suite.testsuite.testcase   // not suite.'**'.findAll { it.name() == 'testcase' }
```

## A step that is not installed fails only on the path that uses it

Without the Lockable Resources plugin, `lock(resource: …)` fails with `No such DSL method 'lock'`, but only when that branch of the pipeline runs. [`ciLock`](../vars/ciLock.groovy) prefers `lock` and otherwise takes a lease on a GitLab project variable: creating a variable whose key already exists fails, so the create call is an atomic acquire. A stale lease (killed agent, controller restart) is taken over after a timeout, and only the missing step itself may trigger the fallback, never a failure inside the body.

## Non-serializable values across a CPS boundary

Objects such as `JsonSlurper` results (lazy maps), matchers and iterators cannot be saved when the pipeline pauses. Use `JsonSlurperClassic`, keep matchers inside `@NonCPS` methods, and return plain lists and maps from them.

## Test the logic outside Jenkins, and guard the copies

The helpers in `vars/` cannot be compiled standalone: they use the pipeline DSL. The unit tests run against adapted copies of their pure methods in `test/src/main/groovy/vars/`, and [`HelperDriftSpec`](../test/src/test/groovy/HelperDriftSpec.groovy) fails the build when a copied method no longer matches the real helper. A separate Gradle task compiles the Mattermost helper with Groovy 2.4.21, the version the controller runs.
