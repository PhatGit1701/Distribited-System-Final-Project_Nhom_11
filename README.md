# BitTorrent-Lite — Hybrid P2P File-Sharing System (Track A)

Hệ thống chia sẻ file P2P phân tán bằng **Java 21, Spring Boot và React** theo đúng yêu cầu đề bài **Track A: Hybrid P2P File-Sharing System ("BitTorrent-Lite")**:
- **Không giới hạn số lượng Peer**: Hệ thống hỗ trợ mở rộng động $N$ peer tùy ý (3, 5, 10+ peers) tham gia hoặc rời khỏi mạng bất cứ lúc nào.
- **Phân tải đa nguồn (Multi-Peer Load Balancing & Round-Robin)**: Khi tải file, Downloader ưu tiên lấy các chunk hiếm trước (*Rarest-First*) và phân bổ lượt tải đồng đều xoay vòng (*Least-Active-Connections + Least-Assigned Round-Robin*) qua tất cả các peer đang giữ chunk đó thay vì dồn vào 1 peer duy nhất.
- **Không cần Docker / PostgreSQL / Redis / Login**: Chạy độc lập trong bộ nhớ RAM (`ConcurrentHashMap`) và đĩa cục bộ.

---

## 1. Phân công 3 Module theo Đề bài

1. **Student 1 — Central Tracker & Directory Server (`common` + `tracker-server`)**:
   - Tạo metadata `.torrent` (`fileSize`, `chunkSize`, `chunkHashes`) trong [`TorrentGenerator.java`](common/src/main/java/vn/nhom11/bittorrent/shared/TorrentGenerator.java) và [`TorrentMetadata.java`](common/src/main/java/vn/nhom11/bittorrent/shared/TorrentMetadata.java).
   - Tracker Server xử lý đồng thời trong [`TrackerController.java`](tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/controller/TrackerController.java) và [`TrackerService.java`](tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/service/TrackerService.java).
   - Theo dõi danh sách active nodes giữ từng chunk và tự động xóa dead peers qua cơ chế **periodic soft-state heartbeats** (`@Scheduled scheduledPrune()`).

2. **Student 2 — Multithreaded Peer Server / Seeder-Uploader (`peer-node`)**:
   - Triển khai phía Server của Peer theo mô hình **Dispatcher / Worker thread model** (Fig. 3-3) trong [`PeerTcpServer.java`](peer-node/src/main/java/vn/nhom11/bittorrent/peer/network/PeerTcpServer.java) và [`PeerConnectionWorker.java`](peer-node/src/main/java/vn/nhom11/bittorrent/peer/network/PeerConnectionWorker.java).
   - Lắng nghe yêu cầu tải chunk qua TCP, đọc block từ đĩa qua [`ChunkStore.java`](peer-node/src/main/java/vn/nhom11/bittorrent/peer/repository/ChunkStore.java).
   - Thực thi chính sách **"tit-for-tat"** (Fig. 2-14) trong [`TitForTatManager.java`](peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/TitForTatManager.java): đo đóng góp trong cửa sổ trượt 10 giây, unchoke top-4 peers mỗi 10 giây và luân phiên 1 optimistic unchoke mỗi 30 giây.

3. **Student 3 — Multithreaded Peer Client / Leecher-Downloader (`peer-node`)**:
   - Truy vấn Tracker lấy danh sách active peers qua [`HttpTrackerClient.java`](peer-node/src/main/java/vn/nhom11/bittorrent/peer/client/HttpTrackerClient.java).
   - Mở kết nối TCP song song (5 luồng worker) tới nhiều Peer servers để tải các chunk khác nhau cùng lúc trong [`ParallelDownloadManager.java`](peer-node/src/main/java/vn/nhom11/bittorrent/peer/service/ParallelDownloadManager.java), tự động chia đều số chunk lấy từ các peer khác nhau.
   - Kiểm tra toàn vẹn SHA-256 từng chunk, ghi ghép file hoàn chỉnh theo đúng offset, và **tự động chuyển sang peer khác (failover)** khi một peer ngắt kết nối hoặc trả dữ liệu lỗi.

---

## 2. Quy trình Chạy Kiểm thử (Testing)

Tại thư mục gốc của dự án (`d:\workspace\HeThongPhanTan`), mở PowerShell và chạy:

### Bước 1: Kiểm thử Frontend (React unit tests)
```powershell
npm --prefix peer-node/frontend test
```

### Bước 2: Kiểm thử Backend (Java JUnit tests cho cả 3 modules)
```powershell
mvn test
```
Toàn bộ các kịch bản cốt lõi được tự động kiểm tra:
- **`CommonTest`**: Chia chunk, băm SHA-256 tạo `.torrent` metadata và đóng gói giao thức nhị phân TCP (`WireCodec`).
- **`TrackerIntegrationTest`**: Đăng ký torrent, cập nhật swarm qua heartbeat và tự động xóa peer chết khi quá hạn TTL (`pruneDeadPeers`).
- **`PeerServerTest`**: Mô hình Dispatcher/Worker phục vụ chunk qua TCP và thuật toán Tit-for-Tat (Top-4 unchoke + 1 Optimistic unchoke).
- **`ParallelDownloadManagerTest`**:
  - `distributesChunksAcrossAvailablePeersInsteadOfSinglePeer`: Chứng minh khi có nhiều peer giữ file, các chunk được chia đều để lấy từ tất cả các peer khác nhau.
  - `usesFiveConcurrentConnectionsAndPositionalWrites`: Tải song song 5 kết nối TCP cùng lúc.
  - `failsOverToAnotherPeerWithoutAdvertisingBadChunk`: Khi 1 peer bị ngắt kết nối / sai hash / choked, tự động chuyển sang peer khác.

---

## 3. Cách Chạy Dự án với $N$ Peers Mở rộng Động

### Cách 1: Dùng script khởi động tự động $N$ Peers (`start-swarm.ps1`)
Bạn có thể khởi động 1 Tracker kèm **bất kỳ số lượng Peer nào** (ví dụ 4, 5, hoặc 8 peers) chỉ bằng 1 lệnh:

```powershell
# Mặc định chạy 1 Tracker (cổng 8080) và 4 Peers (Web: 8081..8084, TCP: 6881..6884)
.\start-swarm.ps1 -Peers 4

# Nếu đã build rồi và muốn bật nhanh 6 Peers mà không cần build lại:
.\start-swarm.ps1 -Peers 6 -SkipBuild
```

### Cách 2: Chạy thủ công hoặc mở thêm Peer mới bất kỳ lúc nào
Sau khi build dự án một lần:
```powershell
npm --prefix peer-node/frontend run build
mvn package -DskipTests
```

1. **Khởi động Tracker Server** (cổng `8080`):
   ```powershell
   java -jar tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar --server.port=8080
   ```
2. **Khởi động bao nhiêu Peer tùy ý** (chỉ cần đổi `--server.port` cho Web UI và `--peer.tcp.port` cho TCP, hoặc để `--peer.tcp.port=0` và `--peer.id` tự sinh ngẫu nhiên):
   ```powershell
   # Peer 1
   java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-1 --server.port=8081 --peer.tcp.port=6881
   # Peer 2
   java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-2 --server.port=8082 --peer.tcp.port=6882
   # Peer 3
   java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-3 --server.port=8083 --peer.tcp.port=6883
   # Peer N (có thể bật thêm bất cứ lúc nào khi mạng đang chạy)
   java -jar peer-node/target/bittorrent-lite.jar --peer.id=peer-4 --server.port=8084 --peer.tcp.port=6884
   ```

### Kịch bản Demo Đa nguồn trên Giao diện Web:
1. Mở `http://localhost:8081` (`peer-1`), bấm **Publish file** và chọn 1 file (ví dụ file 2–10 MB để có nhiều chunk).
2. Mở `http://localhost:8082` (`peer-2`), chọn file trong **File directory** và bấm **Download file**. Sau khi tải xong, cả `peer-1` và `peer-2` đều trở thành Seeder.
3. Mở `http://localhost:8083` (`peer-3`) (hoặc `peer-4`, `peer-5`...), chọn file và bấm **Download file**:
   - Bấm vào các ô trên **Chunk Matrix**: bạn sẽ thấy **Chunk Inspector** hiển thị các chunk được lấy xen kẽ từ cả `peer-1` (`127.0.0.1:6881`) và `peer-2` (`127.0.0.1:6882`).
   - Nếu đang tải trên `peer-4` mà bạn tắt đột ngột cửa sổ terminal của `peer-1`, `peer-4` sẽ tự động failover các chunk đang tải dở sang `peer-2` và `peer-3` mà không bị lỗi file.
