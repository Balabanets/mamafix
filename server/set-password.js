#!/usr/bin/env node
// Задать или сменить пароль панели. Запуск на сервере:
//   docker exec -it mamafix-server node set-password.js
// Пароль не показывается и не сохраняется: на диск пишется только его хеш.
// После смены все открытые входы в панель отменяются.
import path from 'path';
import { fileURLToPath } from 'url';
import { AuthStore, MIN_PASSWORD_LENGTH } from './auth.js';
import { askHidden } from './prompt.js';

const here = path.dirname(fileURLToPath(import.meta.url));

if (!process.stdin.isTTY) {
  console.error('Запустите команду в терминале: пароль вводится вручную.');
  process.exit(1);
}

const store = new AuthStore(process.env.DATA_DIR || path.join(here, 'data'));
console.log(store.admin() ? 'Смена пароля панели MamaFix.' : 'Первый пароль панели MamaFix.');
console.log(`Не короче ${MIN_PASSWORD_LENGTH} символов. При вводе символы не видны.\n`);

const first = await askHidden('Новый пароль: ');
if (first.length < MIN_PASSWORD_LENGTH) {
  console.error(`\nПароль короче ${MIN_PASSWORD_LENGTH} символов. Ничего не изменено.`);
  process.exit(1);
}
const second = await askHidden('Ещё раз: ');
if (first !== second) {
  console.error('\nПароли не совпали. Ничего не изменено.');
  process.exit(1);
}

await store.setPassword(first);
console.log('\nГотово. Войдите в панель с новым паролем.');
process.exit(0);
