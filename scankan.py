#!/usr/bin/env python3
"""
scanner_1901.py - Pemindai multi-perangkat port 1901 untuk Termux & PC.
"""

import argparse
import ipaddress
import os
import shutil
import socket
import subprocess
import sys
import time
import webbrowser
from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import List, Optional, Tuple

PORT = 1901


def is_termux() -> bool:
    return bool(
        os.environ.get("TERMUX_VERSION")
        or "com.termux" in os.environ.get("PREFIX", "")
        or os.path.exists("/data/data/com.termux/files/usr/bin/termux-open-url")
    )


def get_local_ipv4_addresses() -> List[str]:
    ips = set()

    # Metode 1: UDP connect probe (tidak mengirim paket data)
    for target in [("8.8.8.8", 80), ("1.1.1.1", 53), ("192.168.1.1", 80)]:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.settimeout(0.5)
                s.connect(target)
                ip = s.getsockname()[0]
                if ip and not ip.startswith("127.") and not ip.startswith("169.254."):
                    ips.add(ip)
        except OSError:
            pass

    # Metode 2: Hostname resolution
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254."):
                ips.add(ip)
    except OSError:
        pass

    return sorted(ips)


def build_candidate_hosts(local_ips: List[str], custom_subnet: Optional[str] = None) -> List[str]:
    hosts: List[str] = []
    seen = set()

    def add_subnet(cidr: str) -> None:
        net = ipaddress.ip_network(cidr, strict=False)
        for host in net.hosts():
            h = str(host)
            if h not in seen:
                seen.add(h)
                hosts.append(h)

    if custom_subnet:
        add_subnet(custom_subnet)
        return hosts

    for ip in local_ips:
        add_subnet(f"{ip}/24")

    # Fallback umum jaringan rumah/LAN jika IP lokal belum terdeteksi
    if not hosts:
        for fallback in ["192.168.1.0/24", "192.168.0.0/24", "10.0.0.0/24"]:
            add_subnet(fallback)

    return hosts


def check_port_1901(ip: str, timeout: float = 0.35) -> Optional[Tuple[str, float]]:
    start = time.perf_counter()
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.settimeout(timeout)
            result = sock.connect_ex((ip, PORT))
            if result == 0:
                elapsed_ms = (time.perf_counter() - start) * 1000.0
                return (ip, elapsed_ms)
    except OSError:
        pass
    return None


def scan_network(
    subnet: Optional[str] = None,
    timeout: float = 0.35,
    workers: int = 128,
) -> List[Tuple[str, float]]:
    local_ips = get_local_ipv4_addresses()
    candidates = build_candidate_hosts(local_ips, subnet)
    found: List[Tuple[str, float]] = []

    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = {pool.submit(check_port_1901, ip, timeout): ip for ip in candidates}
        for fut in as_completed(futures):
            res = fut.result()
            if res is not None:
                found.append(res)

    found.sort(key=lambda item: tuple(int(part) for part in item[0].split(".")))
    return found


def open_in_browser(url: str) -> bool:
    if is_termux():
        if shutil.which("termux-open-url"):
            try:
                subprocess.run(["termux-open-url", url], check=False)
                return True
            except OSError:
                pass
        if shutil.which("am"):
            try:
                subprocess.run(
                    ["am", "start", "-a", "android.intent.action.VIEW", "-d", url],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    check=False,
                )
                return True
            except OSError:
                pass

    try:
        return bool(webbrowser.open(url))
    except Exception:
        return False


def copy_to_clipboard_termux(text: str) -> None:
    if is_termux() and shutil.which("termux-clipboard-set"):
        try:
            subprocess.run(["termux-clipboard-set", text], check=False)
        except OSError:
            pass


def run_once(args: argparse.Namespace) -> List[str]:
    env_label = "Termux" if is_termux() else "PC"
    local_ips = get_local_ipv4_addresses()
    print(f"[{env_label}] IP lokal: {', '.join(local_ips) if local_ips else 'tidak terdeteksi'}")
    print(f"[SCAN] Memindai port {PORT}...")

    found = scan_network(subnet=args.subnet, timeout=args.timeout, workers=args.workers)
    if not found:
        print(f"[!] Tidak ada perangkat aktif di port {PORT}.")
        return []

    print(f"[OK] Ditemukan {len(found)} perangkat di port {PORT}:")
    for idx, (ip, ms) in enumerate(found, start=1):
        print(f"  {idx}. http://{ip}:{PORT}/  ({ms:.1f} ms)")

    urls = [f"http://{ip}:{PORT}/" for ip, _ in found]

    if args.no_open:
        return urls

    if len(urls) == 1:
        target_url = urls[0]
        copy_to_clipboard_termux(target_url)
        print(f"[OPEN] Membuka {target_url}")
        open_in_browser(target_url)
    else:
        if args.auto_first:
            target_url = urls[0]
            copy_to_clipboard_termux(target_url)
            print(f"[OPEN] Membuka perangkat pertama: {target_url}")
            open_in_browser(target_url)
        else:
            try:
                choice = input("Pilih nomor perangkat untuk dibuka (Enter = 1, 0 = batal): ").strip()
            except EOFError:
                choice = "1"
            if choice != "0":
                idx = int(choice) - 1 if choice.isdigit() and int(choice) >= 1 else 0
                if idx < len(urls):
                    target_url = urls[idx]
                    copy_to_clipboard_termux(target_url)
                    print(f"[OPEN] Membuka {target_url}")
                    open_in_browser(target_url)
                else:
                    print("[!] Nomor pilihan di luar jangkauan.")

    return urls


def main() -> int:
    parser = argparse.ArgumentParser(description="Scanner multi-perangkat port 1901 (Termux & PC)")
    parser.add_argument("--subnet", type=str, default=None, help="Subnet kustom, misal 192.168.1.0/24")
    parser.add_argument("--timeout", type=float, default=0.35, help="Timeout koneksi socket (detik)")
    parser.add_argument("--workers", type=int, default=128, help="Jumlah thread pemindai")
    parser.add_argument("--no-open", action="store_true", help="Hanya tampilkan hasil scan tanpa buka browser")
    parser.add_argument("--auto-first", action="store_true", help="Langsung buka IP pertama jika ada banyak hasil")
    parser.add_argument("--watch", action="store_true", help="Pantau terus perubahan IP / perangkat :1901")
    parser.add_argument("--interval", type=float, default=5.0, help="Jeda detik saat mode --watch")
    args = parser.parse_args()

    if not args.watch:
        run_once(args)
        return 0

    last_urls: List[str] = []
    print(f"[WATCH] Memantau port {PORT} setiap {args.interval} detik (Ctrl+C untuk berhenti)...")
    try:
        while True:
            found = scan_network(subnet=args.subnet, timeout=args.timeout, workers=args.workers)
            urls = [f"http://{ip}:{PORT}/" for ip, _ in found]
            if urls and urls != last_urls:
                print(f"[UPDATE] Daftar perangkat :1901 berubah: {', '.join(urls)}")
                if not args.no_open:
                    copy_to_clipboard_termux(urls[0])
                    open_in_browser(urls[0])
                last_urls = urls
            elif not urls and last_urls:
                print(f"[OFFLINE] Semua perangkat port {PORT} tidak merespons.")
                last_urls = []
            time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\n[STOP] Pemantauan dihentikan.")
        return 0


if __name__ == "__main__":
    sys.exit(main())