// Relocate the meta-build's target dir as well, or project/target/ lands
// in the source tree. Kept in sync with qpxBuildDir in ../build.sbt.
target := file(sys.env.getOrElse("QPX_BUILD_DIR", "../../../../build/qpx")) / "sbt-platform-meta"
