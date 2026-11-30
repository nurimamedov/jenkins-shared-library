# jenkins-shared-library

A Jenkins shared library from CI work on two telecom products. I maintained more than 30 pipelines as the only DevOps engineer on a 40-person team. The code and tests are from that work. Product names, hosts and credential references use placeholders such as `alpha`, `beta` and `example.com`.

A smaller standalone example with dependency waves, status-based retries and readiness probes is [jenkins-pipeline-toolkit](https://github.com/nurimamedov/jenkins-pipeline-toolkit).

## Library helpers

| Helper | What it does |
| --- | --- |
| [`ciLock`](vars/ciLock.groovy) | Mutual exclusion between builds without the Lockable Resources plugin: an atomic lease on a GitLab project variable, owner-checked release, stale-lease takeover, split acquire/release for whole declarative pipelines |
| [`mrFailureReporter`](vars/mrFailureReporter.groovy) | Turns a failed merge request build into a short summary (failed module, compile `file:line`, failing tests, dependency causes) and posts inline GitLab discussions on lines still present in the diff |
| [`flakyTestHelper`](vars/flakyTestHelper.groovy) | A test that passed and failed on the same commit is flaky: recorded in Artifactory and kept from failing the merge request |
| [`allureDeltaHelper`](vars/allureDeltaHelper.groovy) | Separates new regressions from chronic failures by diffing a run's failed tests against the baseline before retries |
| [`lastBuiltRegistry`](vars/lastBuiltRegistry.groovy) | Two stands on the same core commit reuse one product build instead of racing on `~/.m2` |
| [`impactAnalyzer`](vars/impactAnalyzer.groovy) | Maps a git diff to impacted Maven modules and the integration tests to run |
| [`memoryHelper`](vars/memoryHelper.groovy) | Split local Maven repository (private writable head, read-only warm tail) so parallel builds cannot corrupt a shared `~/.m2` |
| [`buildMetricsHelper`](vars/buildMetricsHelper.groovy) | Keeps build durations per job and alerts on regressions |
| [`ciHealthHelper`](vars/ciHealthHelper.groovy) | Heartbeats for critical cron jobs, stuck-stage detection, stand TTL warnings |
| [`autoMergeHelper`](vars/autoMergeHelper.groovy) | Merges a labelled merge request only when approvals, pipeline and discussions allow it |
| [`gitlabHelper`](vars/gitlabHelper.groovy) | GitLab API through `httpRequest` with a masked token: merge request info and lists, inline discussions on diff lines, server-side rebases, pipeline status |
| [`mattermostHelper`](vars/mattermostHelper.groovy) | Build notifications with rate limiting, direct messages to the author, escalation of consecutive failures, live build progress |
| [`configHelper`](vars/configHelper.groovy), [`jdkHelper`](vars/jdkHelper.groovy) | Typed access to [`ci-config.properties`](resources/ci-config.properties); JDK chosen from the project POM with an explicit precedence over job parameters |
| [`versionHelper`](vars/versionHelper.groovy), [`descriptorHelper`](vars/descriptorHelper.groovy), [`jobPathHelper`](vars/jobPathHelper.groovy) | Product versions from POM, job lists per product line for Job DSL seeding, folder layout migration |
| [`cloudQuotaHelper`](vars/cloudQuotaHelper.groovy) | OpenStack quota check before creating test VMs (uses an external `cloudcliHelper` step) |
| [`sshHelper`](vars/sshHelper.groovy), [`dockerRegistryHelper`](vars/dockerRegistryHelper.groovy), [`mavenGlobalSettings`](vars/mavenGlobalSettings.groovy), [`downstreamGitHelper`](vars/downstreamGitHelper.groovy), [`productDriftGit`](vars/productDriftGit.groovy) | SSH with retries, image digests, Maven settings without the Config File Provider, downstream Git helpers |

[`examples/`](examples) holds five pipelines built on the library: merge request auto-merge, a CI watchdog, rerunning open merge requests after a merge into their target, SonarQube analysis and a compile check of the test suite. [`examples/Jenkinsfile`](examples/Jenkinsfile) shows the minimal use.

[docs/cps-pitfalls.md](docs/cps-pitfalls.md) collects Groovy that passes unit tests but breaks under Jenkins CPS and the script sandbox, each item from a real broken build.

## Tests

The helpers use the pipeline DSL and cannot be compiled standalone, so 195 Spock specifications run against adapted copies of their pure logic in `test/src/main/groovy/vars/`. `HelperDriftSpec` fails the build if a copy stops matching the real helper, and a Gradle task compiles the Mattermost helper with Groovy 2.4.21, the version the Jenkins controller runs.

```sh
cd test && ./gradlew test     # JDK 17
```

## Using it

Register the repository as a global pipeline library and load it with `@Library('shared-library') _`. Settings live in `resources/ci-config.properties`; credentials are referenced by Jenkins credential IDs, never stored.

## License

MIT
