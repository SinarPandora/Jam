addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")
// 编译期没人引用的直接依赖：unusedCompileDependencies / unusedCompileDependenciesTest
addSbtPlugin("me.mnedokushev" % "sbt2-explicit-dependencies" % "0.2.2")
