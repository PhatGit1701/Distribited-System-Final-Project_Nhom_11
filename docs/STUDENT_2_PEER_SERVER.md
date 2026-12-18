# Student 2 — Multithreaded Peer Server

## Phạm vi

Module `peer-server` cung cấp TCP uploader, dispatcher/worker, kho chunk đã xác minh và chính sách upload. Seeder chạy độc lập và đăng ký với Tracker của Student 1. Downloader của Student 3 có thể dùng lại các lớp trong module này.

## Luồng hoạt động

1. Seeder đọc file và tạo metadata bằng `TorrentGenerator`, hoặc đọc metadata qua `--torrent`.
2. `ChunkStore.seed` kiểm tra kích thước và hash từng chunk.
3. Dispatcher nhận socket và đưa vào hàng đợi hữu hạn. Worker xử lý phiên TCP, đọc handshake và các yêu cầu chunk.
4. Worker kiểm tra chunk sẵn có và upload slot, đọc đúng byte từ đĩa, kiểm tra hash rồi trả dữ liệu qua `WireCodec`.
5. `TrackerAnnouncer` đăng ký và gửi heartbeat mỗi 5 giây. Khi dừng bình thường, nó gửi sự kiện `stopped`. Nếu tiến trình chết, Tracker loại peer theo TTL.

```mermaid
flowchart LR
    C[Peer downloader] --> D[TCP dispatcher]
    D --> Q[Hàng đợi hữu hạn]
    Q --> W[Worker pool]
    W --> P[UploadPolicy]
    W --> S[ChunkStore]
    A[TrackerAnnouncer] --> T[Tracker REST]
```

Mặc định có 8 worker và hàng đợi 32 kết nối. Khi đầy, server đóng kết nối mới. Socket có thời gian chờ đọc 15 giây. Mỗi worker phục vụ một phiên kết nối tại một thời điểm. Có thể đổi các giá trị khi tạo `PeerServer`.

## Giao thức với Student 3

Dùng trực tiếp `vn.nhom11.bittorrent.shared.WireCodec` và `WireProtocol` trong `common`.

- Sau khi mở TCP, gửi `Handshake(peerId, username, listenPort, fileId)`. Handshake hợp lệ không có phản hồi riêng.
- Gửi `ChunkRequest(fileId, chunkIndex)`, flush output rồi đọc một `Response`. Có thể gửi nhiều yêu cầu tuần tự trên cùng kết nối.
- `OK_DATA` chứa chỉ số và byte chunk. Kiểm tra hash trước khi lưu.
- `CHOKED` nghĩa là chưa có upload slot. Client nên đợi rồi thử lại hoặc chọn nguồn khác.
- `CHUNK_NOT_FOUND` nghĩa là nguồn không có chunk hoặc file được yêu cầu không khớp. `ERROR` báo lỗi đọc hoặc loại bản tin không phù hợp.
- `UploadReport` không có phản hồi. Số byte do phía từ xa khai báo không được dùng để cấp credit. Trường `bytesUploadedToYou` trong `ChunkRequest` cũng không cấp credit.
- Giao thức hiện không truyền thời gian retry. Client cần tự đặt khoảng chờ và giới hạn số lần thử.

Ví dụ trao đổi một chunk, với `socket` đã kết nối đến địa chỉ lấy từ `PeerNodeInfo`.

```java
var out = new DataOutputStream(socket.getOutputStream());
var in = new DataInputStream(socket.getInputStream());
WireCodec.writeRequest(out, new WireCodec.Handshake(myPeerId, username, myPort, metadata.fileId()));
WireCodec.writeRequest(out, new WireCodec.ChunkRequest(metadata.fileId(), index));
out.flush();
var response = WireCodec.readResponse(in);
if (response.status() == WireProtocol.OK_DATA && response.chunkIndex() == index) {
    store.commitVerifiedChunk(index, response.data());
    policy.recordVerifiedDownload(remotePeerId, response.data().length);
}
```

## Tích hợp kho chunk

Tạo một `ChunkStore.open(metadata, storageRoot)` cho peer đang tải. Dùng cùng đối tượng cho downloader và `PeerServer`. `commitVerifiedChunk` kiểm tra độ dài và SHA-256, ghi qua file tạm, sau đó công bố chunk. Khi mở lại kho, các chunk trên đĩa được kiểm tra lại. `availableChunks()` trả tập chỉ số đã xác minh để gửi heartbeat. `isComplete()` cho biết đã đủ chunk.

Nếu file nguồn đã có sẵn, dùng `ChunkStore.seed(metadata, sourcePath)`. Kho này đọc từ file nguồn và không nhận commit. Khi file nguồn thay đổi, lần đọc chunk không khớp sẽ báo lỗi và bỏ chỉ số khỏi tập đã xác minh.

Để chạy peer vừa tải vừa chia sẻ, tạo cùng một `UploadPolicy`, truyền vào `PeerServer` và gọi `recordVerifiedDownload` sau mỗi chunk tải về được xác minh và lưu thành công. `TrackerAnnouncer` có thể dùng với kho đang tải nếu metadata đã tồn tại trên Tracker. Tracker hiện đăng ký mới với giả định có đủ chunk, vì vậy peer chưa hoàn tất chỉ gửi heartbeat và sẽ báo lỗi nếu Tracker chưa có metadata. Khi Tracker khởi động lại, Seeder đầy đủ sẽ đăng ký lại.

## Tit-for-tat

`UploadPolicy(2, Duration.ofSeconds(10), Clock.systemUTC())` cấp tối đa hai slot ưu tiên và một slot luân phiên. Khi có yêu cầu sau khi cửa sổ đổi, policy xếp hạng peer theo số byte đã tải về và xác minh trong cửa sổ trước. Slot luân phiên cho peer mới cơ hội tải. Với Seeder đã đủ file, policy luân phiên phục vụ công bằng vì Seeder không cần tải thêm.

`PeerServer.uploadedBytes()` trả số byte đã gửi thành công theo peer. Log `Upload slots` hiển thị khi danh sách slot thay đổi. Log chi tiết worker và từng chunk dùng mức `FINE` của java.util.logging. Policy dựa trên peer ID do ứng dụng cung cấp và phù hợp cho mô hình thực hành.

## Kiểm thử

Từ thư mục gốc chạy `mvn test`. `PeerServerTest` kiểm tra kho chunk, khôi phục từ đĩa, yêu cầu TCP đồng thời, chunk cuối, chunk không tồn tại và việc ưu tiên theo đóng góp. Xem [README](../README.md) để chạy Seeder cùng Tracker.

## Giới hạn hiện tại

Mỗi `PeerServer` phục vụ một file. Đây là giao thức riêng của dự án, không tương thích trực tiếp với ứng dụng BitTorrent công cộng. Chưa có downloader của Student 3 trong repository này. Khi tích hợp, cần dùng chung `ChunkStore` và `UploadPolicy` trong tiến trình peer.
