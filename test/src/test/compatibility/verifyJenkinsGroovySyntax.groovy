assert GroovySystem.version == '2.4.21'
assert args.length == 1
// Compile the real shared helper with the Groovy version Jenkins runs, without executing any notification.
new GroovyClassLoader().parseClass(new File(args[0]))
println 'Jenkins Groovy 2.4.21 compatibility: Mattermost helper compiled.'
