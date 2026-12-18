# Tài liệu Báo cáo & Giải thích Code — Student 1: Central Tracker & Directory Server

## 1. Phạm vi Phụ trách & Đối chiếu Yêu cầu Đề bài

Theo đề bài **Track A: Hybrid P2P File-Sharing System ("BitTorrent-Lite")**:
> **Student 1 — Central Tracker & Directory Server**: *Implements `.torrent` metadata generation (file size, chunk hashes) and a concurrent Tracker server. Tracks active nodes holding specific file chunks and prunes dead peers via periodic soft-state heartbeats.*

| Yêu cầu trong Đề bài / Giáo trình | Trạng thái | Vị trí cài đặt trong Code hiện tại |
| :--- | :---: | :--- |
| Cắt file thành các chunk kích thước cố định (`256 KiB`), tính mã băm `SHA-256` từng chunk để sinh `.torrent` metadata + công cụ CLI độc lập `generate` / `inspect` / `verify` | **Đạt 100%** | `TorrentMetadata.java`, `TorrentGenerator.java`, `Hashing.java`, `TorrentCli.java` |
| Central Tracker & Directory Server xử lý đồng thời nhiều Peer đăng ký và truy vấn danh mục file (kiểm chứng tải 32 luồng) | **Đạt 100%** | `TrackerController.java`, `TrackerService.java` (`ConcurrentHashMap`), `TrackerConcurrencyTest.java` |
| Theo dõi chính xác danh sách các Peer đang online giữ từng chunk cụ thể của mỗi file (Swarm & Chunk Availability) + tải `.torrent.json` trực tiếp | **Đạt 100%** | `TrackerService.heartbeat()`, `TrackerService.swarm()`, `TrackerService.availability()`, `GET /api/tracker/torrents/{fileId}/download` |
| Cơ chế **Soft-State Heartbeats**: Tự động loại bỏ Peer chết khi quá hạn TTL (`20s`) + lọc ngay lúc đọc + quan sát trực tiếp qua **Tracker Control-Plane Console** (`http://localhost:8080`) | **Đạt 100%** | `TrackerService.scheduledPrune()`, `TrackerObservability.java`, `static/index.html` |

**Liên hệ Lý thuyết Hệ thống Phân tán (Tanenbaum & van Steen, 2nd Ed. — Lecture 01, 02, 04; Ch. 2 §2.2.3 Fig. 2-14 & Prob. 18; Ch. 3 §3.4.1)**:
- **Hybrid P2P (Ch. 2 §2.2.3, Fig. 2-14)**: Kết hợp tra cứu tập trung (Control Plane: `.torrent` metadata + Tracker Directory) với truyền dữ liệu phi tập trung P2P (Data Plane trực tiếp giữa các Peer). Tracker **tuyệt đối không lưu hay trung chuyển byte nội dung file**.
- **Naming Taxonomy (Lecture 02)**: Tách biệt rõ **Name** thân thiện người dùng (`fileName`), **Identifier** bất biến (`fileId`), và **Address** động (`ipAddress:tcpPort`) — Tracker đóng vai trò Directory phân giải `fileId` → danh sách địa chỉ endpoint của các Peer đang hoạt động.
- **Soft-State Server Design (Ch. 3 §3.4.1 & Lecture 04)**: Trạng thái online của Peer có thời hạn sống hữu hạn (`TTL = 20 giây`). Nếu Peer không gửi heartbeat định kỳ để làm mới, Tracker tự động thu hồi trạng thái mà không cần giao thức ngắt kết nối phức tạp khi Peer crash hoặc rớt mạng.
- **HTTP Tracker (Ch. 2, Lab Assignment Prob. 18)**: Sử dụng HTTP REST server chuẩn (Spring Boot + Tomcat đa luồng) làm Tracker để đơn giản hóa Control Plane và dễ giám sát, trong khi truyền chunk P2P dùng giao thức TCP nhị phân riêng.

---

## 2. Sơ đồ Kiến trúc & Luồng Hoạt động của Student 1

```mermaid
sequenceDiagram
    participant CLI as TorrentCli (Standalone)
    participant P1 as Peer 1 (Seeder)
    participant TG as TorrentGenerator (common)
    participant TR as TrackerService + TrackerObservability
    participant UI as Tracker Console (:8080)
    participant P2 as Peer 2 (Leecher)

    Note over CLI,TG: 0. Demo độc lập .torrent CLI (generate / inspect / verify)
    CLI->>TG: generate(file, 256 KiB, trackerUrl) -> file.torrent.json

    Note over P1,TR: 1. Tạo Metadata & Đăng ký Torrent lên Directory
    P1->>TG: generate(file, 256 KiB, trackerUrl)
    TG-->>P1: TorrentMetadata (fileId, fileSize, chunkHashes[])
    P1->>TR: POST /api/tracker/torrents (metadata + IP:Port)
    TR->>TR: Lưu torrents[fileId], swarms[fileId][peer1] & ghi sự kiện REGISTER

    Note over P1,TR: 2. Soft-state Heartbeat định kỳ (mỗi 5 giây)
    P1->>TR: POST /api/tracker/heartbeat (availableChunks, lastHeartbeat = now)

    Note over P2,TR: 3. Leecher khám phá Directory & Swarm
    P2->>TR: GET /api/tracker/torrents & GET /api/tracker/swarm/{fileId}
    TR->>TR: Lọc đọc (read-time isAlive <= 20s)
    TR-->>P2: Danh sách PeerNodeInfo (IP, tcpPort, availableChunks)

    Note over TR,UI: 4. Giám sát trực tiếp & Tự động dọn Dead Peers
    UI->>TR: GET /api/tracker/status (polling 1s: TTL bar, Heatmap, Event Log)
    TR->>TR: @Scheduled pruneDeadPeers() dùng CAS remove(key, current) -> log PEER_PRUNED
```

---

## 3. Danh sách các File Code thuộc Phụ trách của Student 1

| Module | Đường dẫn File | Vai trò chính |
| :--- | :--- | :--- |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/Hashing.java` | Tiện ích băm mật mã `SHA-256` và sinh `fileId`. |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/TorrentMetadata.java` | Java `record` bất biến biểu diễn `.torrent` metadata và validate chặt chẽ (chống Path Traversal, sai số chunk, sai SHA-256). |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/TorrentGenerator.java` | Đọc luồng file theo từng khối `256 KiB`, tính danh sách `chunkHashes`, ghi/đọc file `.torrent.json` (giới hạn tối đa `8 MiB`). |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/HeartbeatRequest.java` | Bản tin JSON Peer gửi lên Tracker định kỳ (`availableChunks` + sự kiện `started`/`completed`/`stopped`). |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/PeerNodeInfo.java` | Thông tin một Peer đang hoạt động trong Swarm kèm mốc `lastHeartbeat`. |
| `common` | `common/src/main/java/vn/nhom11/bittorrent/shared/SwarmAvailability.java` | Thống kê số lượng bản sao cho từng chunk (`availability[]`) và danh sách chunk mất nguồn (`unavailableChunks[]`). |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/TrackerApplication.java` | Điểm khởi chạy Spring Boot của Tracker (`:8080`, `@EnableScheduling`, `Clock` UTC) và điều hướng lệnh `torrent ...` sang `TorrentCli`. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/controller/TrackerController.java` | Tầng REST API nhận request từ Peer và cung cấp endpoint quan sát `/status`, tải `.torrent.json`. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/service/TrackerService.java` | Trái tim của Student 1: Quản lý đồng thời Directory, Swarm, Soft-State TTL và CAS pruning. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/service/TrackerObservability.java` | Bộ đếm `LongAdder` lock-free, ring buffer 200 sự kiện Control Plane và SLF4J structured logging. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/dto/TrackerEvent.java` & `TrackerStatusSnapshot.java` | DTO bất biến cho luồng sự kiện và ảnh chụp trạng thái Control Plane. |
| `tracker-server` | `tracker-server/src/main/java/vn/nhom11/bittorrent/tracker/cli/TorrentCli.java` | Công cụ CLI độc lập: `generate`, `inspect`, `verify` file `.torrent.json`. |
| `tracker-server` | `tracker-server/src/main/resources/static/index.html` | Giao diện **Tracker Control-Plane Console** (HTML/CSS/JS thuần tại `http://localhost:8080`). |

---

## 4. Giải thích Chi tiết Cơ chế Kỹ thuật Chính

### 4.1. Tạo & Kiểm tra `.torrent` Metadata (`TorrentGenerator`, `TorrentMetadata`, `TorrentCli`)
- **Đọc stream chống tràn RAM**: `TorrentGenerator.generate()` đọc từng khối `input.readNBytes(chunkSize)` (`256 KiB`), băm `SHA-256` ngay, kiểm tra `bytesRead == size` để phát hiện file bị sửa ngay trong lúc băm.
- **Xử lý biên chặt chẽ**: Hỗ trợ cả file rỗng (`0 byte` → `0 chunks`), file nhỏ hơn 1 chunk, file chẵn bội số chunk và chunk cuối lẻ (`chunkLength(i) = Math.min(chunkSize, fileSize - i * chunkSize)`).
- **Công cụ CLI độc lập (`TorrentCli`)**:
  - `torrent generate <file> [--chunk-size 262144] [--tracker http://localhost:8080] [--out file.torrent.json]`
  - `torrent inspect <file.torrent.json> [--all]`
  - `torrent verify <file.torrent.json> <local-file>` — băm kiểm tra từng chunk trên đĩa và chỉ rõ chính xác `chunkIndex` nào bị sai lệch nếu dữ liệu hỏng.

### 4.2. Quản lý Directory, Swarm Đồng thời & Soft-State (`TrackerService`)
- **Hai `ConcurrentHashMap` không cần khóa toàn cục khi đọc/heartbeat**:
  - `torrents`: `fileId -> TorrentMetadata`
  - `swarms`: `fileId -> (peerId -> PeerNodeInfo)`
- **`register()` đồng bộ (`synchronized`)**: Chống race condition khi nhiều Peer cùng đăng ký một `fileId`; nếu khác `chunkHashes` lập tức trả `409 CONFLICT` và ghi log `CONFLICT`, bảo vệ tính toàn vẹn danh mục.
- **Lọc kép Soft-State (Read-Time + Background Pruning)**:
  - Mọi truy vấn `swarm()` / `availability()` / `statusSnapshot()` đều lọc `.filter(this::isAlive)` ngay lúc đọc → Peer quá hạn TTL không bao giờ xuất hiện ngay cả khi `@Scheduled` chưa tới chu kỳ chạy.
  - Luồng nền `@Scheduled` mỗi 5 giây gọi `pruneDeadPeers()` sử dụng thao tác nguyên tử **`swarm.remove(entry.getKey(), current)`** (Compare-And-Remove): nếu đúng mili-giây đó Peer vừa kịp gửi heartbeat mới ghi đè giá trị khác vào Map thì lệnh xóa tự động bỏ qua, **không bao giờ xóa nhầm Peer vừa sống lại**.
- **Control-Plane Observability (`TrackerObservability`)**:
  - Dùng `LongAdder` cho bộ đếm và `ConcurrentLinkedDeque` giới hạn 200 sự kiện gần nhất.
  - Chỉ phát log/sự kiện khi trạng thái thực sự thay đổi (`REGISTER`, `PEER_JOIN`, `CHUNK_UPDATE`, `COMPLETED`, `PEER_STOPPED`, `PEER_PRUNED`, `CONFLICT`), không làm nhiễu console bởi các keep-alive heartbeat lặp lại mỗi 5 giây.

---

## 5. Đặc tả REST API của Tracker & Bộ Kiểm thử Tự động

### Bảng REST Endpoints (`TrackerController.java`)

| HTTP Method | Endpoint | Chức năng |
| :---: | :--- | :--- |
| `POST` | `/api/tracker/torrents?peerId=...&username=...&ipAddress=...&tcpPort=...` | Đăng ký `.torrent` metadata mới và thêm Seeder đầu tiên (`201 Created`, `409 Conflict` nếu lệch hash). |
| `GET` | `/api/tracker/torrents` | Lấy danh sách toàn bộ file trong Directory. |
| `GET` | `/api/tracker/torrents/{fileId}` | Lấy chi tiết metadata (kích thước chunk, mảng SHA-256) của 1 file. |
| `GET` | `/api/tracker/torrents/{fileId}/download` | Tải trực tiếp file `.torrent.json` (attachment). |
| `POST` | `/api/tracker/heartbeat` | Gửi heartbeat cập nhật `availableChunks` hoặc rời Swarm tức thì (`event = "stopped"`). |
| `GET` | `/api/tracker/swarm/{fileId}` | Lấy danh sách Peer đang online (đã lọc TTL lúc đọc). |
| `GET` | `/api/tracker/availability/{fileId}` | Thống kê số lượng bản sao cho từng chunk và danh sách chunk `0` nguồn. |
| `GET` | `/api/tracker/status` | Ảnh chụp toàn bộ Control Plane (uptime, metrics, TTL còn lại từng peer, event log) cho Tracker Console. |
| `GET` | `/` | Giao diện **Tracker Control-Plane Console** (`static/index.html`). |

### Bộ kiểm thử tự động chứng minh cho Student 1
Chạy lệnh:
```powershell
mvn -pl common,tracker-server test
```
- **`CommonTest.java`**: File rỗng, file nhỏ hơn 1 chunk, chẵn bội số chunk, lẻ chunk cuối, từ chối metadata sai hash/sai URL/vượt quá `8 MiB`, và framing `WireCodec`.
- **`TrackerIntegrationTest.java` (8 kịch bản MockMvc)**:
  - Đăng ký torrent, cập nhật swarm, `availability` và `pruneDeadPeers` với `MutableClock`.
  - **Read-time expiry**: quá hạn 20s chưa gọi `pruneDeadPeers` nhưng `/swarm` và `/availability` đã ẩn peer chết.
  - **Graceful stop (`stopped`)**: xóa khỏi swarm ngay lập tức, vẫn giữ Directory entry.
  - **Idempotent re-register**: đăng ký lại với IP/Port mới thay thế endpoint cũ, không trùng lặp.
  - **`409 CONFLICT`**, **`400 INVALID_REQUEST` / `MALFORMED_JSON`**, **`404 TORRENT_NOT_FOUND`**, file rỗng `0 byte`, `/status`, `/download` và Web Console HTML.
- **`TrackerConcurrencyTest.java` (3 kịch bản đa luồng)**:
  - **32 luồng đồng thời** chạy `register`, `heartbeat`, `swarm`, `availability`, `statusSnapshot` và `pruneDeadPeers` (đo thông lượng thực tế ops/sec, 0 race condition).
  - **16 luồng tranh chấp `register()` lệch hash** cùng `fileId`: đảm bảo đúng 1 luồng thắng và 15 luồng nhận `409 CONFLICT`.
  - **Kiểm chứng CAS safety**: Peer vừa được hồi sinh bằng heartbeat mới không bao giờ bị `pruneDeadPeers` xóa nhầm.
- **`TorrentCliTest.java`**: Kiểm chứng đầy đủ `generate`, `inspect`, `verify` (file chuẩn pass, sửa 1 byte phát hiện đúng chỉ số chunk hỏng, file cắt cụt báo lệch kích thước).

---

## 6. Kịch bản Demo 3 Phút Riêng cho Student 1

1. **Demo `.torrent` CLI độc lập (~45 giây)**:
   ```powershell
   # Sinh file .torrent.json từ một file mẫu
   java -jar tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar torrent generate sample.bin --out sample.torrent.json
   # Xem nội dung metadata & SHA-256 chunk hashes
   java -jar tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar torrent inspect sample.torrent.json
   # Xác minh tính toàn vẹn từng chunk của file gốc
   java -jar tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar torrent verify sample.torrent.json sample.bin
   ```
2. **Demo Central Tracker & Soft-State TTL trực tiếp (~1 phút 30 giây)**:
   - Mở **Tracker Control-Plane Console** tại `http://localhost:8080`.
   - Khi Peer 1 publish file và Peer 2 tải xong, chỉ cho giảng viên thấy:
     - Directory hiển thị file, bấm **Download `.torrent.json`** tải trực tiếp metadata.
     - **Chunk Availability Heatmap** chuyển từ vàng (`1` nguồn) sang xanh (`2` nguồn).
     - Bảng **Active Swarm** hiển thị thanh đếm ngược **Soft-State TTL (`20s`)** tự reset mỗi 5 giây khi Peer gửi heartbeat.
   - **Tắt đột ngột cửa sổ terminal của `peer-2`** (mô phỏng crash): quan sát trực tiếp thanh TTL của `peer-2` đếm ngược `15s → 10s → 5s → 0s` chuyển đỏ rồi biến mất, đồng thời dòng log **`PEER_PRUNED`** hiện trên cả Tracker Console lẫn terminal Tracker!
3. **Chứng minh Concurrency (~45 giây)**:
   - Chạy `mvn -pl common,tracker-server test` cho thấy toàn bộ kiểm thử (bao gồm stress test **32 luồng đồng thời** và báo cáo thông lượng `ops/sec`) pass 100%.

---

## 7. Câu hỏi Vấn đáp Thường gặp cho Student 1

1. **Hỏi: Tại sao Tracker dùng `ConcurrentHashMap` và lệnh `swarm.remove(key, current)` 2 tham số thay vì `swarm.remove(key)` 1 tham số?**
   - **Trả lời**: Vì nhiều luồng HTTP heartbeat và luồng nền `@Scheduled pruneDeadPeers()` chạy song song. Nếu luồng dọn dẹp vừa thấy `current` hết hạn nhưng ngay tích tắc đó Peer gửi heartbeat mới ghi đè `PeerNodeInfo` mới vào Map, thì `remove(key)` 1 tham số sẽ xóa nhầm bản ghi mới. Dùng `remove(key, current)` (CAS nguyên tử của `ConcurrentHashMap`) chỉ xóa khi giá trị trong Map vẫn đúng là bản ghi `current` cũ.

2. **Hỏi: Tracker có lưu nội dung file không? Nếu Tracker khởi động lại (vì lưu trên RAM) thì Directory có mất vĩnh viễn không?**
   - **Trả lời**: Tracker chỉ lưu metadata (`.torrent`) và vị trí chunk, tuyệt đối không lưu byte file. Khi Tracker khởi động lại, RAM trống nhưng các Peer đang chạy gửi heartbeat mỗi 5 giây: khi nhận mã `404` từ Tracker, Peer tự gọi lại `register()` đẩy metadata từ đĩa cục bộ lên lại Tracker, giúp Directory tự phục hồi (Self-healing soft-state).

3. **Hỏi: Khác biệt giữa Peer rời mạng bình thường (Graceful Stop) và Peer crash đột ngột?**
   - **Trả lời**: Khi rời bình thường (*Stop seeding* / tắt ứng dụng đúng cách), Peer gửi heartbeat `event = "stopped"` nên Tracker xóa tức thì (`0 ms`) và ghi `PEER_STOPPED`. Khi Peer crash hoặc đứt mạng không kịp gửi tin nhắn, cơ chế **Soft-State TTL (`20s`)** kết hợp lọc lúc đọc (`isAlive()`) và `@Scheduled pruneDeadPeers()` (`5s`) sẽ tự loại bỏ và ghi `PEER_PRUNED`.

4. **Hỏi: Cách tính `fileId = SHA-256(fileName + fileSize + chunkSize)` có đánh đổi gì so với băm theo nội dung (`info_hash` trong BitTorrent chuẩn)?**
   - **Trả lời**: Dùng `(fileName, fileSize, chunkSize)` giúp định danh đơn giản và phát hiện xung đột khi ai đó upload file khác nội dung nhưng trùng tên + kích thước (`409 CONFLICT` trong `TrackerService.register()`). Đánh đổi là chưa đạt chuẩn *content-addressable* hoàn toàn (đổi tên file tạo `fileId` khác, và không cho phép 2 file cùng tên cùng kích thước nhưng khác nội dung tồn tại song song). Nếu nâng cấp lên production, `fileId` nên được tính từ `SHA-256` của toàn bộ `chunkHashes` (giống `info_hash` của BitTorrent chuẩn).

5. **Hỏi: Tại sao Tracker dùng `Clock.systemUTC()` (`Instant`) thay vì đồng hồ monotonic (`System.nanoTime()`)? Đánh đổi là gì?**
   - **Trả lời**: Dùng `Clock` giúp đồng nhất timestamp `lastHeartbeat` (hiển thị chính xác trên UI) và dễ tiêm `MutableClock` để test hết hạn TTL xác định trong tích tắc thay vì phải `Thread.sleep(21_000)`. Đánh đổi là wall clock có thể bị ảnh hưởng nếu đồng hồ máy chủ Tracker bị NTP chỉnh lùi/tới đột ngột (dù trường hợp đồng hồ lùi `isAlive()` vẫn an toàn không xóa nhầm peer).

6. **Hỏi: Giới hạn lớn nhất của kiến trúc Central Tracker này là gì theo giáo trình Ch. 2 §2.2.3?**
   - **Trả lời**: Central Tracker là **Single Point of Failure (SPOF)** và nút cổ chai khi quy mô lên hàng triệu peer. Tuy nhiên, nếu Tracker tạm thời sập thì các Peer **đã lấy được danh sách Swarm trước đó vẫn tiếp tục tải chunk P2P bình thường** — chỉ bị ảnh hưởng việc khám phá Peer mới. Hướng mở rộng thực tế là chạy **multi-tracker**, nhân bản cụm Tracker sau Load Balancer, hoặc kết hợp **DHT (Structured P2P Overlay như Chord/Kademlia)** để trackerless discovery.
