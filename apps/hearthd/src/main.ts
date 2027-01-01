import { errorMessage, isHearthError } from '@hearth/core';
import { runCli } from './cli.js';

runCli(process.argv.slice(2)).catch((err: unknown) => {
  const message = isHearthError(err) ? err.message : errorMessage(err);
  process.stderr.write(`错误：${message}\n`);
  process.exit(1);
});
