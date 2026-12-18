import argparse
import asyncio
import contextlib
import getpass
import os


def main():
    parser = argparse.ArgumentParser(description='Start the museum backend using the institute gateway')
    parser.add_argument('--ssh-host')
    parser.add_argument('--ssh-user')
    parser.add_argument('--ssh-port', type=int, default=22)
    parser.add_argument('--tunnel-port', type=int, default=14000)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    if bool(args.ssh_host) != bool(args.ssh_user):
        parser.error('--ssh-host and --ssh-user must be specified together')
    os.environ['MUSEUM_BACKEND'] = 'gateway'
    os.environ['MUSEUM_MOCK'] = '0'
    if not os.environ.get('LITELLM_API_KEY'):
        os.environ['LITELLM_API_KEY'] = getpass.getpass('Project API key (not saved): ')
    with contextlib.ExitStack() as stack:
        if args.ssh_host:
            from gateway_tunnel import GatewayTunnel
            password = getpass.getpass('SSH password (not saved): ')
            tunnel = stack.enter_context(GatewayTunnel(args.ssh_host, args.ssh_user, password,
                                        args.tunnel_port, args.ssh_port))
            del password
            os.environ['MUSEUM_GATEWAY_BASE'] = f'http://127.0.0.1:{tunnel.port}/v1'
        if args.check:
            from engine import create_engine
            print(create_engine().stats())
        else:
            from run import serve
            asyncio.run(serve())


if __name__ == '__main__':
    try:
        main()
    except KeyboardInterrupt:
        pass
    except Exception as error:
        from gateway_client import GatewayError
        detail = str(error) if isinstance(error, GatewayError) else type(error).__name__
        print('Gateway startup failed: ' + detail)
        raise SystemExit(1) from None
