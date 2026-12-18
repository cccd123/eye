import argparse
import getpass
import select
import socketserver
import threading

import paramiko


class GatewayTunnel:
    def __init__(self, host, username, password, local_port=14000, ssh_port=22):
        self.client = paramiko.SSHClient()
        self.client.load_system_host_keys()
        self.client.set_missing_host_key_policy(paramiko.RejectPolicy())
        try:
            self.client.connect(host, port=ssh_port, username=username, password=password,
                                timeout=10, auth_timeout=15, look_for_keys=False, allow_agent=False)
            transport = self.client.get_transport()
            transport.set_keepalive(30)
            probe = transport.open_channel('direct-tcpip', ('127.0.0.1', 4000),
                                           ('127.0.0.1', 0), timeout=10)
            probe.close()

            class Handler(socketserver.BaseRequestHandler):
                def handle(self):
                    channel = None
                    try:
                        channel = transport.open_channel('direct-tcpip', ('127.0.0.1', 4000),
                                                         self.client_address, timeout=10)
                        while transport.is_active():
                            ready, _, _ = select.select([self.request, channel], [], [], 1)
                            for source in ready:
                                data = source.recv(65536)
                                if not data:
                                    return
                                target = channel if source is self.request else self.request
                                target.sendall(data)
                    except (OSError, EOFError, paramiko.SSHException):
                        return
                    finally:
                        if channel is not None:
                            channel.close()

            class Server(socketserver.ThreadingTCPServer):
                daemon_threads = True

            self.server = Server(('127.0.0.1', local_port), Handler)
            self.port = self.server.server_address[1]
            self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
            self.thread.start()
        except Exception:
            self.client.close()
            raise

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.client.close()
        self.thread.join(timeout=5)

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


def main():
    parser = argparse.ArgumentParser(description='Verified SSH tunnel for the institute model gateway')
    parser.add_argument('--host', required=True)
    parser.add_argument('--user', required=True)
    parser.add_argument('--port', type=int, default=14000)
    parser.add_argument('--ssh-port', type=int, default=22)
    args = parser.parse_args()
    password = getpass.getpass('SSH password (not saved): ')
    with GatewayTunnel(args.host, args.user, password, args.port, args.ssh_port) as tunnel:
        del password
        print(f'Gateway tunnel ready: http://127.0.0.1:{tunnel.port}/v1', flush=True)
        try:
            threading.Event().wait()
        except KeyboardInterrupt:
            pass


if __name__ == '__main__':
    main()
