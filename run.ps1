# Convenience launcher.
#
# `java` is not on this machine's PATH (the JDK lives under ActionAgentTools), and the
# gradlew launcher script needs it to start. This sets JAVA_HOME for the current process
# only, then delegates every argument through to Gradle.
#
#   .\run.ps1 bootRun
#   .\run.ps1 test
#   .\run.ps1 build -x test

$ErrorActionPreference = "Stop"

$env:JAVA_HOME = "C:\Users\Mahamud\AppData\Local\ActionAgentTools\jdk-17.0.20+8"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

if (-not (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
    throw "JDK not found at $env:JAVA_HOME - update the path in run.ps1"
}

$gradlew = Join-Path $PSScriptRoot "gradlew.bat"
& $gradlew --console=plain @args
exit $LASTEXITCODE
