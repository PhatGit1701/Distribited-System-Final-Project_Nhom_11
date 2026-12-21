param(
    [ValidateRange(1, 50)]
    [int]$Peers = 4,
    [int]$TrackerPort = 8080,
    [int]$WebBasePort = 8081,
    [int]$TcpBasePort = 6881,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

if (-not $SkipBuild) {
    Write-Host "1. Building React frontend..." -ForegroundColor Cyan
    npm --prefix peer-node/frontend run build
    if ($LASTEXITCODE -ne 0) { throw "Frontend build failed" }

    Write-Host "2. Packaging Maven modules..." -ForegroundColor Cyan
    mvn package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Maven package failed" }
}

$trackerJar = Resolve-Path "tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar"
$peerJar = Resolve-Path "peer-node/target/bittorrent-lite.jar"
$trackerUrl = "http://127.0.0.1:$TrackerPort"

Write-Host "Starting Tracker Server on $trackerUrl ..." -ForegroundColor Green
Start-Process powershell -ArgumentList "-NoExit", "-Command", "java -jar '$trackerJar' --server.port=$TrackerPort"

Start-Sleep -Seconds 2

for ($i = 1; $i -le $Peers; $i++) {
    $peerId = "peer-$i"
    $webPort = $WebBasePort + $i - 1
    $tcpPort = $TcpBasePort + $i - 1
    Write-Host "Starting $peerId -> Web: http://localhost:$webPort | TCP: $tcpPort" -ForegroundColor Yellow
    Start-Process powershell -ArgumentList "-NoExit", "-Command", `
        "java -jar '$peerJar' --peer.id=$peerId --peer.username=$peerId --server.port=$webPort --peer.tcp.port=$tcpPort --peer.tracker-url=$trackerUrl"
}

Write-Host "`nSwarm started with 1 Tracker and $Peers Peers!" -ForegroundColor Green
Write-Host "To add another peer dynamically at any time, run:" -ForegroundColor Cyan
$nextIndex = $Peers + 1
$nextWeb = $WebBasePort + $Peers
$nextTcp = $TcpBasePort + $Peers
Write-Host "java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-$nextIndex --server.port=$nextWeb --peer.tcp.port=$nextTcp --peer.tracker-url=$trackerUrl"
