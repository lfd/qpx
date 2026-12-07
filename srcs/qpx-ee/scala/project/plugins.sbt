// Launcher staging (make stage -> build/qpx/stage/bin/qpx-ee). Only the packaging
// task pulls this in; the RTL/sim build does not depend on it.
addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.10.4")
