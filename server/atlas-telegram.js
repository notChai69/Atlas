'use strict';

const fs = require('node:fs');

const labels = {
  pending: 'Ожидает',
  approved: 'Разрешён',
  denied: 'Отклонён',
  revoked: 'Доступ отозван',
};
const results = {
  approve: 'Запись разрешена',
  deny: 'Заявка отклонена',
  revoke: 'Доступ отозван',
};
const buttons = (text, callback_data) => ({ text, callback_data });
const keyboard = inline_keyboard => ({ reply_markup: { inline_keyboard } });

module.exports = function registerAtlas(bot, configFile = '/etc/atlas-telegram.json') {
  const { owner, secret } = JSON.parse(fs.readFileSync(configFile, 'utf8'));
  if (!/^\d+$/.test(owner) || !/^[a-f0-9]{64}$/.test(secret)) {
    throw new Error('Invalid Atlas bot configuration');
  }
  const privateOwner = (chat, user) =>
    chat?.type === 'private' && String(chat.id) === owner && String(user?.id) === owner;

  async function relay(query = '', decision) {
    const response = await fetch('http://127.0.0.1:18127/admin/atlas' + query, {
      method: decision ? 'POST' : 'GET',
      headers: { 'X-Atlas-Admin': secret, 'Content-Type': 'application/json' },
      body: decision ? JSON.stringify(decision) : undefined,
      signal: AbortSignal.timeout(6000),
    });
    if (response.status === 409) return false;
    if (!response.ok) throw new Error('Atlas control returned ' + response.status);
    return decision ? true : response.json();
  }

  function actions(member) {
    const button = (text, action) => buttons(text, 'atlas:' + action + ':' + member.profile);
    if (member.state === 'pending') return [
      button('Разрешить ' + member.name, 'approve'), button('Отклонить', 'deny'),
    ];
    if (member.state === 'approved') return [button('Отозвать доступ · ' + member.name, 'revoke')];
    return [button('Разрешить снова · ' + member.name, 'approve')];
  }

  async function panel(view = 'pending', page = 0) {
    const list = await relay();
    const filtered = view === 'all' ? list : list.filter(member => member.state === view);
    const last = Math.max(0, Math.ceil(filtered.length / 6) - 1);
    page = Math.min(page, last);
    const current = filtered.slice(page * 6, (page + 1) * 6);
    const titles = { pending: 'Заявки Atlas', approved: 'Игроки с доступом к записи', all: 'Все заявки и игроки Atlas' };
    const text = [
      titles[view],
      '',
      ...current.map(member => member.name + ' · ' + labels[member.state]),
      ...(current.length ? [] : ['Список пуст']),
      ...(last ? ['', 'Страница ' + (page + 1) + ' из ' + (last + 1)] : []),
    ].join('\n');
    const pages = [];
    if (page > 0) pages.push(buttons('←', 'atlas:view:' + view + ':' + (page - 1)));
    if (page < last) pages.push(buttons('→', 'atlas:view:' + view + ':' + (page + 1)));
    const nav = [
      buttons('Заявки', 'atlas:view:pending:0'),
      buttons('Разрешены', 'atlas:view:approved:0'),
      buttons('Все', 'atlas:view:all:0'),
    ];
    const rows = [...current.map(actions), ...(pages.length ? [pages] : []), nav];
    return { text, ...keyboard(rows) };
  }

  bot.onText(/^\/atlas(?:@\w+)?(?:\s|$)/, async message => {
    if (!privateOwner(message.chat, message.from)) return;
    try {
      const { text, ...options } = await panel();
      await bot.sendMessage(owner, text, options);
    } catch {
      await bot.sendMessage(owner, 'Панель Atlas временно недоступна.').catch(() => {});
    }
  });

  bot.on('callback_query', async query => {
    if (!query.data?.startsWith('atlas:')) return;
    if (!privateOwner(query.message?.chat, query.from)) {
      await bot.answerCallbackQuery(query.id, { text: 'Только для владельца.' }).catch(() => {});
      return;
    }
    try {
      const open = /^atlas:view:(pending|approved|all):(\d{1,5})$/.exec(query.data);
      const change = /^atlas:(approve|deny|revoke):([a-f0-9]{32})$/.exec(query.data);
      if (!open && !change) return bot.answerCallbackQuery(query.id).catch(() => {});
      if (change) {
        const action = change[1];
        const applied = await relay('', { action, profile: change[2] });
        await bot.answerCallbackQuery(query.id, { text: applied ? results[action] : 'Статус уже изменился' }).catch(() => {});
      } else {
        await bot.answerCallbackQuery(query.id).catch(() => {});
      }
      const { text, ...options } = await panel(open?.[1] ?? (change[1] === 'revoke' ? 'approved' : 'pending'), Number(open?.[2] ?? 0));
      await bot.editMessageText(text, {
        chat_id: owner,
        message_id: query.message.message_id,
        ...options,
      }).catch(error => {
        if (!error.response?.body?.description?.includes('message is not modified')) throw error;
      });
    } catch {
      await bot.answerCallbackQuery(query.id, { text: 'Действие Atlas недоступно.' }).catch(() => {});
    }
  });

  let notifying = false;
  async function notifications() {
    if (notifying) return;
    notifying = true;
    try {
      for (const member of await relay('?view=notify')) {
        await bot.sendMessage(owner, 'Atlas · запрос на запись карты\n\n' + member.name, keyboard([
          actions(member), [buttons('Все заявки Atlas', 'atlas:view:pending:0')],
        ]));
        await relay('', { action: 'notified', profile: member.profile });
      }
    } catch {
      // The relay can be unavailable during deployment. Unsent notices stay queued.
    } finally {
      notifying = false;
    }
  }

  setInterval(notifications, 10_000).unref();
};
