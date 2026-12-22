param(
    [string]$StudioHome = 'D:\Android\Android Studio',
    [string]$OutputDir = (Join-Path $PSScriptRoot 'build'),
    [switch]$Test,
    [string]$PlatformHome = $StudioHome
)

$ErrorActionPreference = 'Stop'
$studioPath = (Resolve-Path -LiteralPath $StudioHome).ProviderPath
$platformPath = (Resolve-Path -LiteralPath $PlatformHome).ProviderPath
$outputPath = [IO.Path]::GetFullPath($OutputDir)
$java = Join-Path $studioPath 'jbr\bin\java.exe'
$jar = Join-Path $studioPath 'jbr\bin\jar.exe'
$kotlin = Join-Path $studioPath 'plugins\Kotlin\kotlinc\lib'
$staging = Join-Path $outputPath ('build-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $staging 'classes'
$plugin = Join-Path $staging 'codex-chat-for-studio'
$lib = Join-Path $plugin 'lib'
$resources = Join-Path $PSScriptRoot 'src\main\resources'
[xml]$descriptor = Get-Content -LiteralPath (Join-Path $resources 'META-INF\plugin.xml')
$version = $descriptor.'idea-plugin'.version
if ($version -notmatch '^[0-9]+\.[0-9]\.[0-9]$') {
    throw "版本号 $version 不符合发布规则。修订号和次版本号逢十进一，例如 0.7.9 → 0.8.0，0.9.9 → 1.0.0。"
}
$archive = Join-Path $outputPath ("codex-workbench-{0}.zip" -f $version)
[void][IO.Directory]::CreateDirectory($classes)
[void][IO.Directory]::CreateDirectory($lib)

function Invoke-KotlinCompiler([string[]]$Arguments, [string]$ArgumentFile) {
    $Arguments | ForEach-Object { '"' + $_.Replace('\', '/') + '"' } |
        Set-Content -LiteralPath $ArgumentFile -Encoding utf8
    & $java '-Dfile.encoding=UTF-8' -cp (Join-Path $kotlin '*') 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler' ("@$ArgumentFile")
    if ($LASTEXITCODE) { throw 'Kotlin compilation failed.' }
}

try {
    # 发布时用最低支持版本的 API 和运行库编译，避免引用新 IDE 才有的接口。
    $classPath = @(
        Get-ChildItem -LiteralPath (Join-Path $platformPath 'lib') -Filter '*.jar' -File
        # 2025.3 将补丁读取和提交窗口等 VCS 实现放在单独的模块目录。
        $modules = Join-Path $platformPath 'lib\modules'
        if (Test-Path -LiteralPath $modules -PathType Container) {
            Get-ChildItem -LiteralPath $modules -Filter 'intellij.platform.vcs*.jar' -File
        }
        # 从 263 开始，Android Studio 把 VCS API 分到了单独的插件中。
        $vcs = Join-Path $platformPath 'plugins\platform-vcs-plugin\lib'
        if (Test-Path -LiteralPath $vcs -PathType Container) {
            Get-ChildItem -LiteralPath $vcs -Filter '*.jar' -File -Recurse
        }
    ).FullName -join [IO.Path]::PathSeparator
    $common = @('-no-stdlib', '-no-reflect', '-jvm-target', '21', '-jvm-default=no-compatibility')
    $build = Get-Content -LiteralPath (Join-Path $platformPath 'build.txt') -Raw
    # 2024 年平台缺少新版 Kotlin 协程生成代码依赖的 SpillingKt。
    if ($build -match '-(242|243)\.') {
        $common += @('-language-version', '2.0', '-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi')
    }
    # 242 到 261 的 Markdown 解析器将取消令牌标为实验性 API。
    if ($build -match '-(242|243|251|252|253|261)\.') {
        $common += '-opt-in=org.intellij.markdown.ExperimentalApi'
    }
    $sources = (Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src\main\kotlin') -Filter '*.kt' -File -Recurse).FullName
    Invoke-KotlinCompiler ($common + @('-classpath', $classPath, '-d', $classes) + $sources) (Join-Path $staging 'compile.txt')
    if ($Test) {
        $testClasses = Join-Path $staging 'test-classes'
        $testSources = (Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src\test\kotlin') -Filter '*.kt' -File -Recurse).FullName
        $testClassPath = $classPath + [IO.Path]::PathSeparator + $classes
        Invoke-KotlinCompiler ($common + @('-classpath', $testClassPath, "-Xfriend-paths=$classes",
            '-d', $testClasses) + $testSources) (Join-Path $staging 'test-compile.txt')
        $testRun = Join-Path $staging 'test-launch.txt'
        $codex = Get-Command codex.exe -ErrorAction SilentlyContinue | Select-Object -First 1
        # 在独立测试进程里创建 JBLabel 和 JBScrollPane 时使用 Studio 的 Swing 模块参数。
        @('-Djava.awt.headless=true', '-Dfile.encoding=UTF-8',
            '--add-opens=java.desktop/javax.swing=ALL-UNNAMED',
            '--add-opens=java.desktop/javax.swing.plaf.basic=ALL-UNNAMED', '-cp',
            ($testClassPath + [IO.Path]::PathSeparator + $testClasses + [IO.Path]::PathSeparator + $resources),
            'local.androidstudio.codexchat.CodexChatChecksKt', $staging, $PSScriptRoot, $codex.Source) |
            Where-Object { $null -ne $_ } |
            ForEach-Object { '"' + $_.Replace('\', '/') + '"' } | Set-Content -LiteralPath $testRun -Encoding utf8
        & $java ("@$testRun")
        if ($LASTEXITCODE) { throw 'Codex Workbench regression checks failed.' }
        if ($codex) {
            & node (Join-Path $PSScriptRoot 'src\test\resources\real-codex-steer.mjs') $codex.Source $staging
            if ($LASTEXITCODE) { throw 'Live Codex steering regression failed.' }
        }
    }
    & $jar --create --file (Join-Path $lib 'codex-chat-for-studio.jar') -C $classes '.' -C $resources '.' `
        -C $PSScriptRoot 'LICENSE' -C $PSScriptRoot 'PRIVACY.md'
    if ($LASTEXITCODE) { throw 'Plugin packaging failed.' }
    Compress-Archive -LiteralPath $plugin -DestinationPath $archive -Force
    Get-Item -LiteralPath $archive | Select-Object FullName,Length
} finally {
    $resolved = (Resolve-Path -LiteralPath $staging).ProviderPath
    if ([IO.Path]::GetDirectoryName($resolved) -eq $outputPath -and
        (Split-Path $resolved -Leaf) -match '^build-[0-9a-f]{32}$') {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
