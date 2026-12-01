import { request } from '../transport';

export function createWhitelistApi(platform) {
  const call = (sub, body) => request(platform.scope('/manager/whitelist/' + sub), body);
  return {
    getState: () => call('state'),
    approveBlocked: payload => call('approve', payload),
    dismissBlocked: payload => call('dismiss', payload),
    addManual: payload => call('add', payload),
    importHistory: payload => call('import', payload),
    updateNote: payload => call('note', payload),
    removeMember: payload => call('remove', payload),
    toggleEnabled: enabled => call('toggle', { enabled }),
    saveSettings: payload => call('settings', payload),
  };
}
