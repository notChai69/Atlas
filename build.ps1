param(
    [string]$Modrinth = "$env:APPDATA\ModrinthApp",
    [string]$Profile = "Default",
    [string]$Jdk = "$env:USERPROFILE\jdks\jdk-25.0.3+9",
    [switch]$Public
)

$ErrorActionPreference = "Stop"
$meta = Join-Path $Modrinth "meta"
$mods = Join-Path $Modrinth "profiles/$Profile/mods"
$version = "26.3-0.20.1"
$versionDir = Join-Path $meta "versions/$version"
$manifest = Get-Content -LiteralPath "$versionDir/$version.json" -Raw | ConvertFrom-Json
$build = Join-Path $PSScriptRoot "build"
$classes = Join-Path $build "classes"
$dependencies = Join-Path $build "dependencies"

$classes = New-Item -ItemType Directory -Path (Join-Path $build ("classes-" + [guid]::NewGuid().ToString("N")))
New-Item -ItemType Directory -Force -Path $dependencies | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
$fabricApi = Get-ChildItem -LiteralPath $mods -Filter 'fabric-api-*+26.3.jar' | Select-Object -First 1
if (!$fabricApi) { throw "Fabric API for Minecraft 26.3 is missing from $mods" }
$zip = [IO.Compression.ZipFile]::OpenRead($fabricApi.FullName)
try {
    $modules = foreach ($entry in $zip.Entries) {
        if ($entry.Name -match '^fabric-(api-base|lifecycle-events-v1|command-api-v2)-.*\.jar$') {
            $destination = Join-Path $dependencies $entry.Name
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $destination, $true)
            $destination
        }
    }
} finally {
    $zip.Dispose()
}
$xaeroLib = Join-Path $dependencies "xaerolib-fabric-26.3-1.8.5.jar"
$zip = [IO.Compression.ZipFile]::OpenRead("$mods/xaeroworldmap-fabric-26.3-1.47.2.jar")
try {
    $entry = $zip.GetEntry("META-INF/jars/xaerolib-fabric-26.3-1.8.5.jar")
    [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $xaeroLib, $true)
} finally {
    $zip.Dispose()
}
$mixinExtras = Join-Path $dependencies "mixinextras-fabric-0.5.5.jar"
$loader = Join-Path $meta "libraries/net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar"
$zip = [IO.Compression.ZipFile]::OpenRead($loader)
try {
    $entry = $zip.GetEntry("META-INF/jars/mixinextras-fabric-0.5.5.jar")
    [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $mixinExtras, $true)
} finally {
    $zip.Dispose()
}

$classpath = @(
    "$versionDir/$version.jar"
    "$mods/xaerominimap-fabric-26.3-26.6.2.jar"
    "$mods/xaeroworldmap-fabric-26.3-1.47.2.jar"
    "$mods/voxy-0.2.20-beta.jar"
    (Get-ChildItem -LiteralPath $mods -Filter 'modmenu-*.jar' | Select-Object -First 1 -ExpandProperty FullName)
    $xaeroLib
    $mixinExtras
    $modules
    foreach ($library in $manifest.libraries) {
        $relative = $library.downloads.artifact.path
        if (!$relative) {
            $group, $artifactName, $artifactVersion, $classifier = $library.name -split ':'
            $suffix = if ($classifier) { "-$classifier" } else { "" }
            $relative = "$($group.Replace('.', '/'))/$artifactName/$artifactVersion/$artifactName-$artifactVersion$suffix.jar"
        }
        $path = Join-Path "$meta/libraries" $relative
        if (Test-Path -LiteralPath $path -PathType Leaf) { $path }
    }
)
$sources = Get-ChildItem -LiteralPath "$PSScriptRoot/src/main/java" -Filter '*.java' -File -Recurse |
    Select-Object -ExpandProperty FullName

& "$Jdk/bin/javac.exe" --release 25 -encoding UTF-8 -proc:none -classpath ($classpath -join ';') -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "Compilation failed" }

$mod = Get-Content -LiteralPath "$PSScriptRoot/src/main/resources/fabric.mod.json" -Raw | ConvertFrom-Json
$output = $build
if ($Public) {
    $output = Join-Path $build "public"
    New-Item -ItemType Directory -Force -Path $output | Out-Null
}
$artifact = Join-Path $output "atlas-$($mod.version).jar"
$invite = if (!$Public -and (Test-Path -LiteralPath "$PSScriptRoot/.invite")) { @('-C', $PSScriptRoot, '.invite') }
& "$Jdk/bin/jar.exe" --create --file $artifact -C $classes . -C "$PSScriptRoot/src/main/resources" . @invite
if ($LASTEXITCODE -ne 0) { throw "Packaging failed" }
Get-Item -LiteralPath $artifact
