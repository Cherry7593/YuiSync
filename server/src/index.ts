import { loadConfig } from './config.js';
import { buildServer } from './server.js';

const config = loadConfig();
const server = await buildServer(config);
const { httpUrl, wsUrl } = await server.listen();
server.app.log.info({ httpUrl, wsUrl, devAuth: config.devAuth }, 'YuiSync 同步服务已启动');

let shuttingDown = false;
for (const signal of ['SIGINT', 'SIGTERM'] as const) {
  process.on(signal, () => {
    if (shuttingDown) return;
    shuttingDown = true;
    server.app.log.info({ signal }, '正在关闭');
    server
      .close()
      .then(() => process.exit(0))
      .catch((err: unknown) => {
        server.app.log.error({ err }, '关闭失败');
        process.exit(1);
      });
  });
}
