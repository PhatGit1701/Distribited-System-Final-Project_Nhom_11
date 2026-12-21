# BitTorrent-Lite — Hybrid P2P File-Sharing System (Track A)

Hệ thống chia sẻ file P2P phân tán bằng **Java 21, Spring Boot và React** theo đúng đề bài **Track A: Hybrid P2P File-Sharing System ("BitTorrent-Lite")**:
- **Không giới hạn số lượng Peer**: Hỗ trợ mở rộng động $N$ peer tùy ý (3, 5, 10+ peers) tham gia hoặc rời khỏi mạng bất cứ lúc nào.
- **Tương thích xuyên suốt 4 Maven Modules**:
  - `common`: `.torrent` metadata, băm `SHA-256` và giao thức nhị phân TCP chung (`WireCodec` / `WireProtocol`).
  - `tracker-server` (**Student 1**): Central Tracker & Directory Server (cổng `8080`), `.torrent` CLI (`TorrentCli`) và **Tracker Control-Plane Console** (`http://localhost:8080`).
  - `peer-server` (**Student 2 CLI Seeder**): Standalone Multithreaded Peer Server (Dispatcher/Worker + `UploadPolicy` Tit-for-Tat + `TrackerAnnouncer`).
  - `peer-node` (**Student 2 & Student 3 Full Servent + Swarm Web Dashboard**): Vừa làm Uploader (`PeerTcpServer` + `TitForTatManager`) vừa làm Downloader song song đa nguồn (`ParallelDownloadManager`), tích hợp giao diện **Swarm React Dashboard** và bảng đo thực nghiệm **Client-Server vs. P2P Speed Benchmark**.

---

## 1. Quy trình Chạy Kiểm thử Tự động (Testing)

Cần JDK 21 trở lên và Maven 3.9+. Tại thư mục gốc của dự án:

```powershell
# 1. Kiểm thử Frontend (React unit tests)
npm --prefix peer-node/frontend test

# 2. Kiểm thử toàn bộ 4 Maven modules (common, tracker-server, peer-server, peer-node)
mvn test
```

Các bộ kiểm thử tự động bao phủ đầy đủ mọi tiêu chí đề bài:
- **`common`** (`CommonTest`, `SafeFileNamesTest`, `ProtocolValidationTest`): Chia chunk, tạo `.torrent` metadata, chống Path Traversal và kiểm chứng đóng gói khung nhị phân TCP (`WireCodec`).
- **`tracker-server`** (`TrackerIntegrationTest`, `TrackerConcurrencyTest`, `TorrentCliTest`): Đăng ký torrent, 32 luồng đồng thời, cập nhật swarm qua heartbeat, xóa dead peers theo Soft-State TTL (`pruneDeadPeers`) và CLI `generate` / `inspect` / `verify`.
- **`peer-server`** (`PeerServerTest`, `TrackerAnnouncerAndQueueTest`): Mô hình Dispatcher/Worker, giới hạn hàng đợi kết nối, thuật toán Tit-for-Tat (`UploadPolicy`) và chu kỳ `TrackerAnnouncer`.
- **`peer-node`** (`ParallelDownloadManagerTest`, `PeerServerTest`, `LocalFileLifecycleTest`, `BenchmarkServiceTest`, `CrossModuleSwarmIntegrationTest`): Tải song song 5 luồng đa nguồn, Rarest-First, kiểm chứng SHA-256, ghép file định vị, tự động chuyển nguồn (Failover), phối hợp trực tiếp giữa `TrackerService` + `peer-server` + `peer-node`, và so sánh tốc độ Client-Server vs. P2P.

---

## 2. Build và Chạy Hệ thống

### Cách 1: Khởi chạy nhanh 1 Tracker + $N$ Peers (Full Swarm UI)
```powershell
.\start-swarm.ps1 -Peers 4
# Nếu đã build sẵn và muốn bật nhanh 6 Peers:
.\start-swarm.ps1 -Peers 6 -SkipBuild
```
- **Tracker Control-Plane Console**: `http://localhost:8080`
- **Peer Swarm Dashboards**: `http://localhost:8081` .. `http://localhost:8084`

### Cách 2: Build và chạy thủ công từng thành phần
```powershell
npm --prefix peer-node/frontend run build
mvn package -DskipTests

# 1. Mở Tracker Server (cổng 8080)
java -jar tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar --server.port=8080

# 2. Mở các Peer Node (Full Servent + Web UI)
java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-1 --server.port=8081 --peer.tcp.port=6881
java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-2 --server.port=8082 --peer.tcp.port=6882

# 3. (Tùy chọn) Chạy thêm Standalone CLI Seeder của module peer-server cùng chia sẻ vào Swarm
java -jar peer-server/target/peer-server-0.1.0-SNAPSHOT.jar README.md --tracker http://localhost:8080 --port 6885 --host 127.0.0.1 --peer-id cli-seed1
```
