import { useEffect, useState } from 'react';
import { pollAvailability } from './api.mjs';

export function useAvailability(fileId, token, revision, onUnauthorized) {
  const [result, setResult] = useState(null);
  useEffect(() => {
    if (!fileId || !token) return;
    return pollAvailability(fileId, state => setResult({ fileId, token, revision, state }), onUnauthorized);
  }, [fileId, token, revision, onUnauthorized]);
  if (!fileId || !token) return { status: 'idle' };
  return result?.fileId === fileId && result.token === token && result.revision === revision
    ? result.state : { status: 'loading' };
}
