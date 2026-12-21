import { useCallback, useEffect, useReducer, useRef, useState } from 'react';
import { Client } from '@stomp/stompjs';
import { request } from './api.mjs';
import { initialState, reducer } from './model.mjs';
import { subscribeToNodeEvents } from './eventStream.mjs';

export function useNode() {
  const [state, dispatch] = useReducer(reducer, initialState);
  const [initializing, setInitializing] = useState(true);
  const [connection, setConnection] = useState('offline');
  const [notice, setNotice] = useState(null);
  const [busy, setBusy] = useState('');
  const syncRef = useRef(async () => {});

  const handleError = useCallback((error) => {
    setNotice({ kind: 'error', text: error.message || 'The node could not be reached.' });
  }, []);

  useEffect(() => {
    let active = true;
    const restore = async () => {
      try {
        const node = await request('/status');
        if (active) dispatch({ type: 'NODE', node });
      } catch {
        if (active) setNotice({ kind: 'error', text: 'The local node is unavailable. Check that the peer process is running.' });
      } finally {
        if (active) setInitializing(false);
      }
    };
    restore();
    return () => { active = false; };
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    const update = () => request('/status', { signal: controller.signal })
      .then(node => dispatch({ type: 'NODE', node }))
      .catch(() => {});
    const timer = setInterval(update, 8000);
    return () => { clearInterval(timer); controller.abort(); };
  }, []);

  useEffect(() => {
    let active = true;
    let generation = 0;
    let socketReady = false;
    const controller = new AbortController();
    const synchronize = async () => {
      const current = ++generation;
      dispatch({ type: 'SYNC_START', generation: current });
      if (socketReady) setConnection('syncing');
      try {
        const snapshot = await request('/snapshot', { signal: controller.signal });
        if (!active || current !== generation) return;
        dispatch({ type: 'SNAPSHOT', snapshot, generation: current });
        if (socketReady) setConnection('live');
      } catch (error) {
        if (active && error.name !== 'AbortError') handleError(error);
      }
    };
    syncRef.current = synchronize;
    setConnection('connecting');
    const client = new Client({
      webSocketFactory: () => new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/ws`),
      reconnectDelay: 3000,
      heartbeatIncoming: 10000,
      heartbeatOutgoing: 10000,
      connectionTimeout: 8000,
      onConnect: () => {
        if (!active) return;
        socketReady = false;
        subscribeToNodeEvents(client, {
          isActive: () => active,
          onSync: () => {
            socketReady = true;
            synchronize();
          },
          onEvent: event => dispatch({ type: 'EVENT', event, generation }),
          onError: () => setNotice({ kind: 'error', text: 'An unreadable node event was received. Refresh the snapshot to resync.' }),
        });
      },
      onWebSocketClose: () => {
        if (active) { socketReady = false; setConnection('reconnecting'); }
      },
      onStompError: () => {
        if (active) setConnection('reconnecting');
      },
    });
    synchronize();
    client.activate();
    return () => {
      active = false;
      controller.abort();
      syncRef.current = async () => {};
      client.deactivate();
    };
  }, [handleError]);

  const refresh = useCallback(async () => {
    await syncRef.current();
  }, []);

  const mutate = async (key, path, method, body, success) => {
    setBusy(key);
    try {
      const result = await request(path, { method, body });
      if (success) setNotice({ kind: 'success', text: success });
      await refresh();
      return result;
    } catch (error) {
      handleError(error);
      return null;
    } finally { setBusy(''); }
  };

  const publish = async file => {
    const form = new FormData();
    form.append('file', file);
    return mutate('publish', '/publish', 'POST', form, `Published ${file.name} to the tracker.`);
  };

  const session = { csrfToken: 'local' };

  return {
    state, session, initializing, connection, notice, busy, refresh, publish,
    dismissNotice: () => setNotice(null),
    startDownload: fileId => mutate(fileId, '/downloads', 'POST', { fileId }),
    cancelDownload: fileId => mutate(fileId, `/downloads/${encodeURIComponent(fileId)}`, 'DELETE'),
    stopSeeding: (fileId, fileName) => mutate(fileId, `/files/${encodeURIComponent(fileId)}/stop-seeding`, 'POST', undefined, `Stopped seeding ${fileName || 'file'}. File remains on local disk.`),
    resumeSeeding: (fileId, fileName) => mutate(fileId, `/files/${encodeURIComponent(fileId)}/resume-seeding`, 'POST', undefined, `Resumed seeding ${fileName || 'file'} to the swarm.`),
    deleteLocalFile: (fileId, fileName) => mutate(fileId, `/files/${encodeURIComponent(fileId)}`, 'DELETE', undefined, `Deleted local copy of ${fileName || 'file'} from this peer.`),
    handleError,
  };
}
