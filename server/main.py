"""Телефон-колонка: сервер на ПК.

Захватывает звук, который играет на компьютере (loopback), и отдаёт его
по Wi-Fi приложению на телефоне. Телефон играет через динамик, проводные
или Bluetooth-наушники - куда он сам направит звук.

Протокол (TCP):
  клиент подключается -> сервер шлёт строку JSON с форматом
  {"rate": 48000, "channels": 2, "bits": 16}
  дальше кадры: 4 байта длины (big-endian) + PCM16 данные.
"""
import json
import queue
import socket
import struct
import sys
import threading

import numpy as np

PORT = 9000
DISCOVERY_PORT = 9001
SAMPLE_RATE = 48000
CHANNELS = 2
CHUNK_FRAMES = 2048
QUEUE_SIZE = 8


def to_pcm16(data) -> bytes:
    """float32 -> 16-бит PCM (межкадрово), с приведением числа каналов."""
    samples = np.asarray(data, dtype=np.float32)
    if samples.ndim == 1:
        samples = samples.reshape(-1, 1)
    if samples.shape[1] == 1 and CHANNELS == 2:
        samples = np.repeat(samples, 2, axis=1)
    elif samples.shape[1] > CHANNELS:
        samples = samples[:, :CHANNELS]
    pcm = (np.clip(samples, -1.0, 1.0) * 32767).astype(np.int16)
    return pcm.tobytes()


HEADER = (json.dumps({"rate": SAMPLE_RATE, "channels": CHANNELS, "bits": 16}) + "\n").encode()

clients = set()


class Client:
    """Один телефон. Очередь маленькая: старые куски выбрасываем, чтобы не копить задержку."""

    def __init__(self, conn: socket.socket, addr) -> None:
        self.conn = conn
        self.addr = addr
        self.queue: queue.Queue = queue.Queue(maxsize=QUEUE_SIZE)
        self.alive = True
        threading.Thread(target=self._run, daemon=True).start()

    def push(self, frame: bytes) -> None:
        if self.queue.full():
            try:
                self.queue.get_nowait()
            except queue.Empty:
                pass
        try:
            self.queue.put_nowait(frame)
        except queue.Full:
            pass

    def _run(self) -> None:
        try:
            self.conn.sendall(HEADER)
            while self.alive:
                frame = self.queue.get()
                if frame is None:
                    break
                self.conn.sendall(frame)
        except OSError:
            pass
        finally:
            self.alive = False
            try:
                self.conn.close()
            except OSError:
                pass
            clients.discard(self)
            print(f"[-] Отключился: {self.addr[0]}")

    def stop(self) -> None:
        self.alive = False
        try:
            self.queue.put_nowait(None)
        except queue.Full:
            pass


def capture_loop() -> None:
    import soundcard as sc

    speaker = sc.default_speaker()
    if speaker is None:
        print("Не найдено устройство вывода звука.")
        return
    mic = sc.get_microphone(id=str(speaker.name), include_loopback=True)
    if mic is None:
        print("Windows не даёт записать звук с этого устройства.")
        return
    print(f"[+] Захват звука: {speaker.name} ({SAMPLE_RATE} Гц, {CHANNELS} кан.)")
    with mic.recorder(samplerate=SAMPLE_RATE, channels=CHANNELS) as recorder:
        while True:
            data = recorder.record(numframes=CHUNK_FRAMES)
            pcm = to_pcm16(data)
            frame = struct.pack(">I", len(pcm)) + pcm
            for client in list(clients):
                client.push(frame)


def discovery_loop(port: int) -> None:
    """Отвечает приложению на поиск ПК в сети (UDP)."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("0.0.0.0", DISCOVERY_PORT))
    while True:
        try:
            data, addr = sock.recvfrom(1024)
        except OSError:
            return
        if data.strip() != b"PHONE-SPEAKER?":
            continue
        answer = json.dumps(
            {"app": "phone-speaker", "name": socket.gethostname(), "port": port}
        ).encode()
        try:
            sock.sendto(answer, addr)
        except OSError:
            pass


def local_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else PORT
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("0.0.0.0", port))
    server.listen(5)
    print("=" * 56)
    print("  Телефон-колонка - сервер PC")
    print(f"  Адрес: {local_ip()}:{port}")
    print("  Введите этот адрес в приложении на телефоне.")
    print("  Остановить: Ctrl+C")
    print("=" * 56)

    threading.Thread(target=capture_loop, daemon=True).start()
    threading.Thread(target=discovery_loop, args=(port,), daemon=True).start()

    try:
        while True:
            conn, addr = server.accept()
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            print(f"[+] Подключился: {addr[0]}")
            clients.add(Client(conn, addr))
    except KeyboardInterrupt:
        print("\nОстановка сервера.")
    finally:
        for client in list(clients):
            client.stop()
        server.close()


if __name__ == "__main__":
    main()
