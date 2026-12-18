# BitTorrent-Lite

Dự án Java 21 / Maven cho hệ thống chia sẻ file P2P có Tracker tập trung.

- `common` chứa metadata, SHA-256 và giao thức TCP chung.
- `tracker-server` là Tracker của Student 1.
- `peer-server` là Seeder/Uploader của Student 2.
- Downloader của Student 3 chưa có trong bản mã hiện tại. API tích hợp được mô tả trong [tài liệu Peer Server](docs/STUDENT_2_PEER_SERVER.md).

## Build và chạy

Cần JDK 21 trở lên và Maven 3.9. Chạy từ thư mục gốc.

```powershell
mvn test
mvn package
```

Mở Tracker trong một terminal.

```powershell
java -jar tracker-server/target/tracker-server-0.1.0-SNAPSHOT.jar
```

Mở terminal khác và chọn file muốn chia sẻ.

```powershell
java -jar peer-server/target/peer-server-0.1.0-SNAPSHOT.jar README.md --tracker http://localhost:8080 --port 6881 --host 127.0.0.1 --peer-id seed1
```

Mở [Tracker Console](http://localhost:8080) để xem file và peer đang hoạt động. Chạy thêm Seeder với cùng file, cổng và peer ID khác để thử nhiều nguồn. Khi chạy trên LAN, đặt `--host` thành địa chỉ IP LAN có thể truy cập của máy Seeder và dùng địa chỉ Tracker tương ứng.

Có thể dùng `--torrent path/to/file.torrent.json` để đọc metadata đã tạo. File nguồn phải khớp toàn bộ hash. Dùng `--help` để xem tùy chọn.
