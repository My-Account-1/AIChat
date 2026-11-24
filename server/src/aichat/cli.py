"""部署启动和管理员账号命令。"""

import argparse
from getpass import getpass
from pathlib import Path

import uvicorn

from aichat.modules.accounts import Accounts
from aichat.api.accounts import LoginRequest, ProfilePatch
from aichat.config import Settings
from aichat.storage.database import DATABASE_FILENAME, Database


def main() -> None:
    """密码通过交互输入，避免进入命令历史或进程参数。"""
    parser = argparse.ArgumentParser(description = 'AIChat server')
    parser.add_argument('--config', type = Path)
    commands = parser.add_subparsers(dest = 'command', required = True)
    commands.add_parser(name = 'serve')
    proxy = commands.add_parser(name = 'render-caddy')
    proxy.add_argument('site')
    commands.add_parser(name = 'rebuild-memory')
    sticker = commands.add_parser(name = 'import-sticker')
    sticker.add_argument('path', type = Path)
    sticker.add_argument('--description', default = '')
    sticker.add_argument('--tag', action = 'append', default = [])
    create = commands.add_parser(name = 'create-account')
    create.add_argument('--username', required = True)
    create.add_argument('--nickname', required = True)
    arguments = parser.parse_args()
    settings = Settings.load(path = arguments.config)
    if arguments.command == 'render-caddy':
        from aichat.deployment import caddy_site

        try:
            print(caddy_site(settings = settings, site = arguments.site))
        except ValueError as error:
            parser.error(message = str(error))
    elif arguments.command == 'create-account':
        password = getpass(prompt = 'Password: ')
        if password != getpass(prompt = 'Confirm password: '):
            parser.error(message = 'Passwords do not match')
        LoginRequest(username = arguments.username, password = password, device_id = 'administrator')
        nickname = ProfilePatch(nickname = arguments.nickname).nickname
        account_id = Accounts(
            database = Database(directory = settings.server.data_dir),
            options = settings.server,
        ).create(
            username = arguments.username,
            password = password,
            nickname = nickname,
        )
        print(account_id)
    elif arguments.command == 'rebuild-memory':
        from aichat.modules.memory.index import MemoryIndex
        from aichat.modules.moments.memory import MomentMemory

        database_path = settings.server.data_dir / DATABASE_FILENAME
        if not database_path.is_file():
            parser.error(message = f'找不到数据库文件 {database_path}，请指定已有数据库的数据目录')
        database = Database(directory = settings.server.data_dir)
        index = MemoryIndex(database = database, options = settings.memory, semantic = None)
        index.initialize(rebuild = True)
        MomentMemory(database = database, options = settings.memory, semantic = None).clear()
        print('Memory index cleared. Start the server to rebuild it.')
        database.engine.dispose()
    elif arguments.command == 'import-sticker':
        from aichat.modules.media.assets import Assets

        database = Database(directory = settings.server.data_dir)
        assets = Assets(
            database = database,
            options = settings.media,
            annotate = settings.sticker_model() is not None and settings.credentials.public_sticker_account_id is not None,
        )
        value = assets.import_sticker(path = arguments.path, description = arguments.description, tags = arguments.tag)
        print(value['id'])
        database.engine.dispose()
    else:
        from aichat.app import create_app

        restart_requested = False

        def request_restart() -> None:
            nonlocal restart_requested
            restart_requested = True
            server.should_exit = True

        server = uvicorn.Server(
            config = uvicorn.Config(
                app = create_app(settings = settings, restart = request_restart),
                host = settings.server.host,
                port = settings.server.port,
                workers = 1,
            ),
        )
        server.run()
        if restart_requested or not server.started:
            raise SystemExit(1)


if __name__ == '__main__':
    main()
