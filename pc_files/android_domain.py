from zeroconf import Zeroconf, ServiceBrowser
import webbrowser
import time
import sys

opened = False

class MyListener:
    def add_service(self, zc, type_, name):
        global opened

        if "command-hub" not in name.lower():
            return

        try:
            info = zc.get_service_info(type_, name)
            if info:
                addresses = info.parsed_addresses()
                if addresses:
                    ip = addresses[0]
                    url = f"http://{ip}:{info.port}"

                    print(f"Found CommandHub service: {name}")
                    print(f"Opening browser at: {url}")

                    # prevent opening multiple tabs
                    if not opened:
                        opened = True
                        webbrowser.open(url)
        except Exception as e:
            print(f"Error resolving service {name}: {e}", file=sys.stderr)

    def update_service(self, zc, type_, name):
        pass

    def remove_service(self, zc, type_, name):
        print(f"Service removed: {name}")

def main():
    zeroconf = Zeroconf()
    browser = ServiceBrowser(
        zeroconf,
        "_http._tcp.local.",
        MyListener()
    )

    print("Searching for local CommandHub mDNS HTTP service...")

    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        print("\nStopping mDNS browser.")
    finally:
        zeroconf.close()

if __name__ == "__main__":
    main()
