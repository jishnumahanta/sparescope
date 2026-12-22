#!/usr/bin/env python3
"""Watch the iPhone microscope over its USB cable instead of Wi-Fi (macOS, no installs).

    python3 usb_bridge.py                       then open http://localhost:8090/
    python3 usb_bridge.py --wifi 192.168.1.64   no cable: same page over Wi-Fi, which unlocks
                                                one-click copy and the "Smooth video" stream

Forwards localhost:8090 to the app's port on the iPhone through macOS's own usbmuxd
service. Only this computer can connect. Ctrl+C stops it.
"""
import argparse, plistlib, socket, struct, sys, threading

USBMUXD = "/var/run/usbmuxd"


def read_exact(s, n):
    data = b""
    while len(data) < n:
        chunk = s.recv(n - len(data))
        if not chunk:
            raise ConnectionError("usbmuxd closed the connection")
        data += chunk
    return data


def request(s, message):
    body = plistlib.dumps({"ClientVersionString": "microscope", "ProgName": "microscope",
                           "kLibUSBMuxVersion": 3, **message})
    s.sendall(struct.pack("<IIII", len(body) + 16, 1, 8, 1) + body)
    size = struct.unpack("<IIII", read_exact(s, 16))[0]
    return plistlib.loads(read_exact(s, size - 16))


def mux():
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect(USBMUXD)
    return s


def usb_devices():
    with mux() as s:
        found = request(s, {"MessageType": "ListDevices"}).get("DeviceList", [])
    return [d for d in found if d["Properties"].get("ConnectionType") == "USB"]


WIFI_HOST = None


def connect_phone(port):
    """Socket to the app over USB. The device id changes on every replug, so look it up each time."""
    if WIFI_HOST:
        s = socket.create_connection((WIFI_HOST, port), timeout=4)
        s.settimeout(None)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        return s
    devices = usb_devices()
    if not devices:
        raise ConnectionError("no iPhone on USB: plug it in, unlock it and tap Trust")
    s = mux()
    try:
        code = request(s, {"MessageType": "Connect", "DeviceID": devices[0]["DeviceID"],
                           "PortNumber": socket.htons(port)}).get("Number")
        if code != 0:
            raise ConnectionError(f"nothing answers on phone port {port} (code {code}): open the Microscope app")
        return s
    except BaseException:
        s.close()
        raise


def pump(src, dst):
    try:
        while data := src.recv(262144):
            dst.sendall(data)
    except OSError:
        pass
    for s in (src, dst):
        try:
            s.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


def serve(client, ports):
    with client:
        error = None
        for port in ports:
            try:
                phone = connect_phone(port)
                break
            except (OSError, ConnectionError) as e:
                error = e
        else:
            print("Can't connect:", error, flush=True)
            return
        with phone:
            client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            t = threading.Thread(target=pump, args=(client, phone), daemon=True)
            t.start()
            pump(phone, client)
            t.join()


def main():
    global WIFI_HOST
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--phone-port", type=int, help="port shown in the app (default: try 8080, then 8081)")
    ap.add_argument("--local-port", type=int, default=8090)
    ap.add_argument("--wifi", metavar="ADDRESS", help="phone's Wi-Fi address, to use Wi-Fi instead of the cable")
    a = ap.parse_args()
    WIFI_HOST = a.wifi
    ports = [a.phone_port] if a.phone_port else [8080, 8081]
    if not WIFI_HOST:
        print("iPhone on USB:", "yes" if usb_devices() else "not yet (plug it in, unlock it, tap Trust)")
    with socket.create_server(("127.0.0.1", a.local_port)) as server:
        print(f"Open http://localhost:{a.local_port}/   (Ctrl+C to stop)", flush=True)
        while True:
            client, _ = server.accept()
            threading.Thread(target=serve, args=(client, ports), daemon=True).start()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(0)
