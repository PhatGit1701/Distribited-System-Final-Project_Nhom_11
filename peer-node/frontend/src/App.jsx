import React, { useEffect, useMemo, useRef, useState } from 'react';
import { useNode } from './useNode.js';
import { request } from './api.mjs';
import { selectAvailableFile } from './selection.mjs';
import { chunkDetails, transferStats, chunkAvailability } from './model.mjs';
import { useAvailability } from './useAvailability.js';

function Icon({ name, size = 20, ...props }) {
  const paths = {
    grid: <><rect x="3" y="3" width="7" height="7" rx="1.7" /><rect x="14" y="3" width="7" height="7" rx="1.7" /><rect x="3" y="14" width="7" height="7" rx="1.7" /><rect x="14" y="14" width="7" height="7" rx="1.7" /></>,
    network: <><circle cx="12" cy="5" r="3" /><circle cx="5" cy="18" r="3" /><circle cx="19" cy="18" r="3" /><path d="M10.5 7.5 6.5 15.5M13.5 7.5l4 8M8 18h8" /></>,
    transfer: <><path d="M7 3v17m-4-4 4 4 4-4M17 21V4m-4 4 4-4 4 4" /></>,
    activity: <path d="M2 12h5l3-8 4 16 3-8h5" />,
    arrow: <path d="m9 5 7 7-7 7" />,
    download: <><path d="M12 3v12m-5-5 5 5 5-5M4 16v4a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-4" /></>,
    upload: <><path d="M12 16V4M7 9l5-5 5 5M4 16v4a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-4" /></>,
    file: <><path d="M14 2H5a1 1 0 0 0-1 1v18a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1V8zM14 2v6h6M8 13h8M8 17h5" /></>,
    refresh: <><path d="M20 7v5h-5M4 17v-5h5M6.1 6a8 8 0 0 1 13.3 4M4.6 14A8 8 0 0 0 18 18" /></>,
    check: <path d="m5 12 4 4L19 6" />,
    shield: <><path d="m12 2 8 4v6c0 5-8 10-8 10S4 17 4 12V6z" /><path d="m8 12 3 3 5-6" /></>,
    terminal: <><path d="m4 6 5 5-5 5M12 18h8" /></>,
    close: <path d="m6 6 12 12M6 18 18 6" />,
    copy: <><rect x="8" y="8" width="13" height="13" rx="2" /><path d="M16 8V3H3v13h5" /></>,
    user: <><circle cx="12" cy="8" r="4" /><path d="M4 22v-3a8 8 0 0 1 16 0v3" /></>,
    plus: <path d="M12 5v14M5 12h14" />,
    pause: <><path d="M9 5v14M15 5v14" /></>,
    play: <polygon points="7 5 19 12 7 19 7 5" />,
    trash: <><path d="M3 6h18" /><path d="M8 6V4a1 1 0 0 1 1-1h6a1 1 0 0 1 1 1v2" /><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" /><path d="M10 11v6M14 11v6" /></>,
    clock: <><circle cx="12" cy="12" r="9" /><path d="M12 6v6l4 2" /></>,
    search: <><circle cx="10" cy="10" r="7" /><path d="m15 15 6 6" /></>,
    info: <><circle cx="12" cy="12" r="9" /><path d="M12 11v6M12 7v1" /></>,
  };
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true" {...props}>{paths[name] || paths.grid}</svg>;
}

const statusText = {
  PENDING: 'Pending', DOWNLOADING: 'Downloading', VERIFYING: 'Verifying', COMPLETED: 'Verified',
  FAILED_RETRYING: 'Retrying', QUEUED: 'Queued', FAILED: 'Failed', CANCELLED: 'Cancelled',
  SEEDING: 'Seeding', STOPPED: 'Stopped seeding',
};
const activeStatuses = new Set(['QUEUED', 'DOWNLOADING']);
const seedingStatuses = new Set(['COMPLETED', 'SEEDING']);
const completeLocalStatuses = new Set(['COMPLETED', 'SEEDING', 'STOPPED']);
const bytes = value => {
  if (!Number.isFinite(value)) return '—';
  if (value === 0) return '0 B';
  const index = Math.min(3, Math.floor(Math.log(value) / Math.log(1024)));
  return `${(value / 1024 ** index).toLocaleString(undefined, { maximumFractionDigits: index ? 2 : 0 })} ${['B', 'KiB', 'MiB', 'GiB'][index]}`;
};
const date = value => value ? new Date(value).toLocaleString() : '—';
const time = value => value ? new Date(value).toLocaleTimeString(undefined, { hour12: false }) : '—';
const short = value => value ? `${value.slice(0, 8)}…${value.slice(-5)}` : '—';

function Badge({ status, children, className = '' }) {
  return <span className={`badge status-${String(status || '').toLowerCase()} ${className}`}><i />{children || statusText[status] || status || 'Unknown'}</span>;
}

function Modal({ title, eyebrow, children, onClose, wide = false, dismissOnBackdrop = true, busy = false }) {
  const ref = useRef(null);
  useEffect(() => {
    const previous = document.activeElement;
    ref.current.showModal();
    return () => previous?.focus();
  }, []);
  return <dialog ref={ref} className={`modal ${wide ? 'modal-wide' : ''}`} onCancel={event => {
    event.preventDefault();
    if (dismissOnBackdrop && !busy) onClose();
  }} onClick={event => {
    if (!dismissOnBackdrop || busy || event.target !== event.currentTarget) return;
    const bounds = event.currentTarget.getBoundingClientRect();
    if (event.clientX < bounds.left || event.clientX > bounds.right || event.clientY < bounds.top || event.clientY > bounds.bottom) onClose();
  }}>
    <div className="modal-heading"><div><span className="eyebrow">{eyebrow}</span><h2>{title}</h2></div><button type="button" className="icon-button" aria-label="Close dialog" disabled={busy} onClick={onClose}><Icon name="close" /></button></div>
    {children}
  </dialog>;
}

function PublishModal({ onClose, publish, busy, onPublished, error }) {
  const [file, setFile] = useState(null);
  const [dragging, setDragging] = useState(false);
  const submit = async event => {
    event.preventDefault();
    if (!file) return;
    const metadata = await publish(file);
    if (metadata) { onPublished(metadata.fileId); onClose(); }
  };
  return <Modal title="Share something useful." eyebrow="Publish to the swarm" onClose={onClose}>
    <p className="modal-intro">The node splits your file into chunks, computes SHA-256 hashes, and announces it to the tracker.</p>
    <form onSubmit={submit} className="form-stack">
      <label className={`drop-zone ${dragging ? 'dragging' : ''}`} onDragOver={event => { event.preventDefault(); setDragging(true); }} onDragLeave={() => setDragging(false)} onDrop={event => { event.preventDefault(); setDragging(false); if (event.dataTransfer.files[0]) setFile(event.dataTransfer.files[0]); }}>
        <span className="drop-icon"><Icon name="upload" size={27} /></span>
        <strong>{file ? file.name : 'Drop your file here'}</strong><span>{file ? bytes(file.size) : 'or click to choose a file'}</span>
        <input type="file" aria-label="File to publish" onChange={event => setFile(event.target.files[0] || null)} />
      </label>
      {error && <p className="form-error" role="alert">{error}</p>}
      <button className="button primary full" disabled={!file || busy === 'publish'}>{busy === 'publish' ? 'Hashing & publishing…' : 'Publish file'}<Icon name="upload" size={17} /></button>
    </form>
    <div className="security-note"><Icon name="info" size={16} /><span>Keep this node running so others can download.</span></div>
  </Modal>;
}

function HashValue({ value, label }) {
  const [copied, setCopied] = useState(false);
  return <div className="hash-field"><span>{label}</span><div><code>{value || 'Not available yet'}</code>{value && <button className="icon-button" type="button" aria-label={`Copy ${label}`} onClick={async () => { try { await navigator.clipboard.writeText(value); setCopied(true); setTimeout(() => setCopied(false), 1800); } catch { setCopied(false); } }}><Icon name={copied ? 'check' : 'copy'} size={15} /></button>}</div></div>;
}

function Inspector({ metadata, chunk, index, download, availability, onClose }) {
  const details = chunkDetails(metadata, chunk, index);
  if (!details) return null;
  return <section className="inspector" aria-label={`Chunk ${index} inspector`}>
    <div className="inspector-title"><div><span className="eyebrow">CHUNK INSPECTOR</span><h3>Chunk <span className="mono">{String(index).padStart(3, '0')}</span><Badge status={details.status} /></h3></div><button className="icon-button" type="button" aria-label="Close chunk inspector" onClick={onClose}><Icon name="close" size={17} /></button></div>
    <dl className="detail-grid">
      <div><dt>Swarm availability</dt><dd>{chunkAvailability(availability, metadata.fileId, index).label}</dd></div>
      <div><dt>Byte offset</dt><dd>{details.offset.toLocaleString()} <small>B</small></dd></div>
      <div><dt>Chunk length</dt><dd>{details.length.toLocaleString()} <small>B</small></dd></div>
      <div><dt>Download time</dt><dd>{details.downloadDurationMs || details.status === 'COMPLETED' ? `${details.downloadDurationMs.toLocaleString()} ms` : '—'}</dd></div>
      <div><dt>Source peer</dt><dd>{details.sourceUsername || 'Unassigned'}<small className="block mono">{details.sourcePeerId || '—'}</small></dd></div>
      <div><dt>Endpoint</dt><dd className="mono">{details.sourceEndpoint || '—'}</dd></div>
      <div><dt>Attempts</dt><dd>{details.attemptCount}</dd></div>
    </dl>
    <div className="hash-grid"><HashValue label="Expected SHA-256" value={details.expectedHash} /><HashValue label="Received SHA-256" value={details.sha256Hash} /></div>
    <details className="history" open={details.failoverHistory.length > 0}><summary>Failover history <span>{details.failoverHistory.length} events</span></summary>{details.failoverHistory.length ? <ol>{details.failoverHistory.map((entry, i) => <li key={i}>{typeof entry === 'string' ? entry : JSON.stringify(entry)}</li>)}</ol> : <p>No failovers recorded for this chunk.</p>}</details>
    <div className="inspector-foot"><span>Bytes {details.offset.toLocaleString()}–{details.end.toLocaleString()}</span><span>Transfer started {date(download?.startedAt)}</span>{download?.finishedAt && <span>Finished {date(download.finishedAt)}</span>}</div>
  </section>;
}

function ChunkMatrix({ metadata, download, peers, node, selectedChunk, setSelectedChunk, busy, startDownload, cancelDownload, onStopSeeding, onResumeSeeding, onDeleteLocal, connection, availability }) {
  const [page, setPage] = useState(0);
  const [mode, setMode] = useState('progress');
  const unavailable = metadata && availability?.status === 'ready' && availability.data?.fileId === metadata.fileId
    ? availability.data.availability.filter((count, index) => index < metadata.totalChunks && count === 0).length : 0;
  const canRedownloadFromPeers = useMemo(() => {
    if (!metadata) return false;
    if (metadata.totalChunks === 0) return true;
    const remoteChunks = new Set();
    for (const peer of peers || []) {
      if (peer.peerId !== node?.peerId) {
        for (const idx of peer.availableChunks || []) remoteChunks.add(idx);
      }
    }
    return remoteChunks.size >= metadata.totalChunks;
  }, [metadata, peers, node?.peerId]);
  useEffect(() => { setPage(0); }, [metadata?.fileId]);
  const chunks = download?.chunks || [];
  const chunkMap = useMemo(() => new Map(chunks.map(chunk => [chunk.chunkIndex, chunk])), [chunks]);
  const stats = metadata ? transferStats(metadata, chunks) : { percent: 0, verifiedChunks: 0, verifiedBytes: 0, activeChunks: 0 };
  const pageSize = 256;
  const pageCount = metadata ? Math.max(1, Math.ceil(metadata.totalChunks / pageSize)) : 1;
  const active = activeStatuses.has(download?.status);
  const completed = completeLocalStatuses.has(download?.status);
  const seeding = seedingStatuses.has(download?.status);
  const stoppedSeeding = download?.status === 'STOPPED';
  const hasLocalEntry = Boolean(download) && !active;

  const onKeyDown = (event, index) => {
    const container = event.currentTarget.parentElement;
    const columns = getComputedStyle(container).gridTemplateColumns.split(' ').length;
    const delta = { ArrowLeft: -1, ArrowRight: 1, ArrowUp: -columns, ArrowDown: columns }[event.key];
    let target = delta === undefined ? event.key === 'Home' ? 0 : event.key === 'End' ? metadata.totalChunks - 1 : index : index + delta;
    target = Math.max(0, Math.min(metadata.totalChunks - 1, target));
    if (target !== index) {
      event.preventDefault();
      const nextPage = Math.floor(target / pageSize);
      if (nextPage !== page) setPage(nextPage);
      setSelectedChunk(target);
      requestAnimationFrame(() => document.getElementById(`chunk-${target}`)?.focus());
    }
  };

  return <section id="transfers" className="panel matrix-panel">
    <div className="panel-heading"><div className="section-title"><span className="title-icon violet"><Icon name="grid" size={18} /></span><h2>Chunk Matrix</h2><span className={`live-label ${connection === 'live' ? '' : 'not-live'}`}><i />{connection === 'live' ? 'LIVE' : 'SNAPSHOT'}</span></div>{metadata && <span className="muted mono small">{metadata.totalChunks} chunks</span>}</div>
    {metadata ? <>
      <div className="transfer-file"><span className="file-icon"><Icon name="file" /></span><div><h3 title={metadata.fileName}>{metadata.fileName}</h3><p>{bytes(metadata.fileSize)} <span>·</span> {bytes(metadata.chunkSize)} per chunk <span>·</span> <span className="mono">{short(metadata.fileId)}</span></p></div><Badge status={download?.status || 'PENDING'}>{download ? undefined : 'Ready to download'}</Badge></div>
      <div className="transfer-progress"><div><span><strong>{Math.round(stats.percent)}%</strong> verified</span><span className="mono">{stats.verifiedChunks} / {metadata.totalChunks}</span></div><div className="progress-track" role="progressbar" aria-label="Verified chunks" aria-valuenow={Math.round(stats.percent)} aria-valuemin="0" aria-valuemax="100"><span style={{ width: `${stats.percent}%` }} /></div><div className="progress-meta"><span>{bytes(stats.verifiedBytes)} of {bytes(metadata.fileSize)}</span><span>{stats.activeChunks ? `${stats.activeChunks} chunks in flight` : stoppedSeeding ? 'On local disk · not sharing chunks' : completed ? 'All chunks verified' : active ? 'Waiting for peers' : 'SHA-256 verification'}</span></div></div>
      <div className="matrix-mode" role="group" aria-label="Chunk matrix mode">{['progress', 'availability'].map(value => <button type="button" key={value} className="button small-button" aria-pressed={mode === value} onClick={() => setMode(value)}>{value === 'progress' ? 'Progress' : 'Availability'}</button>)}</div>
      {unavailable > 0 && <div className="transfer-error" role="status"><Icon name="info" size={17} /><span>{unavailable} chunk{unavailable === 1 ? ' has' : 's have'} no live source. Peers must return or share these chunks before they can be downloaded.</span></div>}
      {mode === 'availability' && availability.status !== 'ready' && <p className="availability-status" role="status">{availability.status === 'error' ? `Availability could not be loaded: ${availability.error}. Retrying automatically.` : 'Loading live source counts…'}</p>}
      <div className="matrix-legend">{mode === 'progress' ? ['COMPLETED', 'DOWNLOADING', 'VERIFYING', 'PENDING', 'FAILED_RETRYING'].map(status => <span key={status}><i className={`chunk-${status.toLowerCase()}`} />{statusText[status]}</span>) : [['zero', '0 sources'], ['scarce', '1 source'], ['many', '2+ sources'], ['unknown', 'Unknown']].map(([key, label]) => <span key={key}><i className={`availability-${key}`} />{label}</span>)}</div>
      <div className="chunk-grid" role="group" aria-label="Numbered chunks. Use arrow keys to move; click or press Enter to inspect.">
        {Array.from({ length: Math.min(pageSize, Math.max(0, metadata.totalChunks - page * pageSize)) }, (_, position) => {
          const index = position + page * pageSize;
          const status = chunkMap.get(index)?.status || 'PENDING';
          const sources = chunkAvailability(availability, metadata.fileId, index);
          const label = mode === 'availability' ? sources.label : statusText[status] || status;
          return <button key={index} type="button" id={`chunk-${index}`} className={`chunk-cell ${mode === 'availability' ? `${sources.className} availability-cell` : `chunk-${status.toLowerCase()}`} ${selectedChunk === index ? 'chunk-selected' : ''}`} aria-label={`Chunk ${index}, ${label}`} aria-pressed={selectedChunk === index} title={`Chunk ${index} · ${label}`} onClick={() => setSelectedChunk(index)} onKeyDown={event => onKeyDown(event, index)}>{mode === 'availability' ? <><small>#{index}</small><strong>{sources.count ?? '?'}</strong></> : String(index).padStart(2, '0')}</button>;
        })}
        {metadata.totalChunks === 0 && <p className="empty-inline">This empty file has no chunks.</p>}
      </div>
      {pageCount > 1 && <div className="matrix-pagination"><button type="button" className="text-button" disabled={page === 0} onClick={() => setPage(page - 1)}>Previous</button><span>Chunks {page * pageSize}–{Math.min(metadata.totalChunks, (page + 1) * pageSize) - 1}</span><button type="button" className="text-button" disabled={page + 1 >= pageCount} onClick={() => setPage(page + 1)}>Next</button></div>}
      <div className="matrix-help"><Icon name="info" size={14} /><span>Select a chunk to inspect its source, hashes, and transfer history.</span></div>
      {selectedChunk !== null && <Inspector metadata={metadata} chunk={chunkMap.get(selectedChunk)} index={selectedChunk} download={download} availability={availability} onClose={() => setSelectedChunk(null)} />}
      {download?.error && <div className="transfer-error" role="alert"><Icon name="info" size={17} /><span>{download.error}</span></div>}
      <div className="transfer-actions">
        <span><Icon name="shield" size={14} />Integrity checked, chunk by chunk</span>
        <div className="action-btn-group">
          {completed && <>
            <a className="button small-button primary" href={`/api/node/files/${encodeURIComponent(metadata.fileId)}`} download><Icon name="download" size={15} />Save file</a>
            {seeding && (
              <button type="button" className="button small-button" disabled={!!busy} onClick={() => onStopSeeding(metadata.fileId, metadata.fileName)} title="Leave swarm and stop serving chunks (file stays on disk)">
                <Icon name="pause" size={14} />Stop seeding
              </button>
            )}
            {stoppedSeeding && (
              <button type="button" className="button small-button" disabled={!!busy} onClick={() => onResumeSeeding(metadata.fileId, metadata.fileName)} title="Re-join swarm and serve chunks again">
                <Icon name="play" size={14} />Resume seeding
              </button>
            )}
            <button
              type="button"
              className="button small-button"
              disabled={!!busy || !canRedownloadFromPeers}
              title={!canRedownloadFromPeers ? 'No other online peers hold all chunks to re-download from' : 'Re-download all chunks from other peers in the swarm'}
              onClick={() => startDownload(metadata.fileId)}
            >
              <Icon name="refresh" size={14} />Re-download
            </button>
          </>}
          {active ? (
            <button type="button" className="button small-button" disabled={!!busy} onClick={() => cancelDownload(metadata.fileId)}>
              <Icon name="pause" size={15} />Cancel transfer
            </button>
          ) : !completed && (
            <button
              type="button"
              className="button small-button primary"
              disabled={!!busy || unavailable > 0}
              title={unavailable > 0 ? 'Cannot download: one or more chunks have 0 online sources' : undefined}
              onClick={() => startDownload(metadata.fileId)}
            >
              <Icon name="download" size={16} />{busy === metadata.fileId ? 'Starting…' : unavailable > 0 ? 'No seeders online' : ['FAILED', 'CANCELLED'].includes(download?.status) ? 'Retry download' : 'Download file'}
            </button>
          )}
          {hasLocalEntry && (
            <button
              type="button"
              className="button small-button danger-button"
              disabled={!!busy}
              title="Delete only this file's local chunks, bitfield, and metadata on this peer's disk"
              onClick={() => {
                if (window.confirm(`Delete local copy of "${metadata.fileName}" on this peer?\n\nOnly this file will be removed from this peer's disk. Other files will not be affected.`)) {
                  onDeleteLocal(metadata.fileId, metadata.fileName);
                }
              }}
            >
              <Icon name="trash" size={14} />Delete local
            </button>
          )}
        </div>
      </div>
    </> : <div className="empty-state matrix-empty"><span className="empty-matrix" aria-hidden="true">{Array.from({ length: 20 }, (_, i) => <i key={i} />)}</span><h3>Every chunk tells a story.</h3><p>Select a file from the directory to follow its journey through the swarm.</p></div>}
  </section>;
}

function Directory({ torrents, downloads, selectedId, setSelectedId, onPublish, refresh, initializing }) {
  const [query, setQuery] = useState('');
  const filtered = torrents.filter(file => file.fileName.toLowerCase().includes(query.toLowerCase()));
  return <section id="directory" className="panel directory-panel"><div className="panel-heading"><div className="section-title"><span className="title-icon"><Icon name="file" size={18} /></span><h2>File directory</h2><span className="count-pill">{torrents.length}</span></div><button className="icon-button" type="button" aria-label="Refresh directory" onClick={refresh}><Icon name="refresh" size={17} /></button></div>
    <div className="directory-search"><Icon name="search" size={16} /><input aria-label="Search files" placeholder="Find a file in the swarm…" value={query} onChange={event => setQuery(event.target.value)} /></div>
    <div className="directory-label"><span>NAME / SIZE</span><span>STATE</span></div>
    <div className="file-list">{filtered.map(file => {
      const st = downloads[file.fileId]?.status;
      return <button type="button" key={file.fileId} className={`file-row ${file.fileId === selectedId ? 'selected' : ''}`} onClick={() => setSelectedId(file.fileId)} aria-pressed={file.fileId === selectedId}>
        <span className="file-icon"><Icon name="file" size={20} /></span>
        <span className="file-info"><strong title={file.fileName}>{file.fileName}</strong><span>{bytes(file.fileSize)} <b>·</b> {file.totalChunks} chunks</span></span>
        <span className={`file-state ${seedingStatuses.has(st) ? 'is-seeding' : st === 'STOPPED' ? 'is-stopped' : ''}`}>
          {seedingStatuses.has(st) ? <Icon name="check" size={16} /> : st === 'STOPPED' ? <Icon name="pause" size={15} /> : activeStatuses.has(st) ? <Icon name="transfer" size={16} /> : <Icon name="arrow" size={16} />}
        </span>
      </button>;
    })}{!filtered.length && <div className="empty-state directory-empty"><Icon name="network" size={30} /><h3>{initializing ? 'Finding your node…' : query ? 'No matching files' : 'The swarm is ready.'}</h3><p>{query ? 'Try a different file name.' : 'Publish a file or wait for another peer to share one.'}</p></div>}</div>
    <div className="publish-callout"><span className="title-icon violet"><Icon name="upload" size={20} /></span><div><strong>Have something to share?</strong><p>Make a file available to your peers.</p></div><button type="button" className="icon-button publish-plus" aria-label="Publish a file" onClick={onPublish}><Icon name="plus" size={20} /></button></div>
  </section>;
}

function PeerTable({ peers, metadata, node, loading, onRefresh }) {
  return <section id="network" className="panel peers-panel"><div className="panel-heading"><div className="section-title"><span className="title-icon teal"><Icon name="network" size={18} /></span><h2>Active peers</h2><span className="count-pill">{peers.length}</span></div><button type="button" className="icon-button" aria-label="Refresh active peers" onClick={onRefresh} disabled={!metadata}><Icon name="refresh" size={17} /></button></div><div className="table-wrap"><table><thead><tr><th>PEER</th><th>ENDPOINT</th><th>AVAILABILITY</th><th>POLICY</th><th>LAST SEEN</th></tr></thead><tbody>{peers.map((peer, index) => {
    const availability = metadata?.totalChunks ? Math.round((peer.availableChunks?.length || 0) / metadata.totalChunks * 100) : 100;
    return <tr key={peer.peerId}><td><div className="peer-name"><span className={`peer-avatar avatar-${index % 3}`}>{(peer.username || peer.peerId || '?').slice(0, 1).toUpperCase()}</span><div><strong>{peer.username || short(peer.peerId)}{node?.peerId === peer.peerId && <span className="you">YOU</span>}</strong><code title={peer.peerId}>{short(peer.peerId)}</code></div></div></td><td className="mono endpoint">{peer.ipAddress}:{peer.tcpPort}</td><td><div className="availability"><div><i style={{ width: `${availability}%` }} /></div><span>{availability}%</span></div></td><td><span className={`policy ${String(peer.titForTatStatus || '').toLowerCase().includes('choke') && !String(peer.titForTatStatus).toLowerCase().includes('unchoke') ? 'policy-choked' : ''}`}>{String(peer.titForTatStatus || 'Available').replaceAll('_', ' ')}</span></td><td className="muted small">{time(peer.lastHeartbeat)}</td></tr>;
  })}{!peers.length && <tr><td colSpan="5"><div className="empty-inline"><Icon name="network" size={19} /><span>{loading ? 'Discovering peers…' : metadata ? 'No peers announced for this file yet.' : 'Select a file to explore its swarm.'}</span></div></td></tr>}</tbody></table></div></section>;
}

function BenchmarkPanel({ metadata, peers, node, onError }) {
  const [tab, setTab] = useState('live');
  const [fileSizeMb, setFileSizeMb] = useState(4);
  const [uploadLimitMbPerSec, setUploadLimitMbPerSec] = useState(4);
  const [report, setReport] = useState(null);
  const [liveResult, setLiveResult] = useState(null);
  const [running, setRunning] = useState(false);
  const [copiedMd, setCopiedMd] = useState(false);

  const remoteProviders = useMemo(
    () => (peers || []).filter(p => p.peerId !== node?.peerId && (p.availableChunks?.length || 0) > 0),
    [peers, node?.peerId]
  );

  useEffect(() => {
    request('/benchmark').then(data => { if (data?.rows) setReport(data); }).catch(() => { });
    request('/benchmark/live').then(data => { if (data?.fileId) setLiveResult(data); }).catch(() => { });
  }, []);

  const runLiveTest = async () => {
    if (!metadata?.fileId) return;
    setRunning(true);
    try {
      const result = await request(`/benchmark/live/${encodeURIComponent(metadata.fileId)}`, { method: 'POST' });
      setLiveResult(result);
    } catch (error) {
      onError(error);
    } finally {
      setRunning(false);
    }
  };

  const runComparison = async () => {
    setRunning(true);
    try {
      const result = await request('/benchmark', {
        method: 'POST',
        body: { fileSizeMb: Number(fileSizeMb), uploadLimitMbPerSec: Number(uploadLimitMbPerSec), peerCounts: [1, 2, 4, 6] },
      });
      setReport(result);
    } catch (error) {
      onError(error);
    } finally {
      setRunning(false);
    }
  };

  const exportCsv = () => {
    if (!report?.rows?.length) return;
    const header = 'Concurrent_Peers,File_Size_MB,Upload_Cap_MBps,Client_Server_ms,Client_Server_MBps,P2P_Swarm_ms,P2P_Swarm_MBps,Speedup_x';
    const lines = report.rows.map(r => `${r.peers},${report.fileSizeMb},${report.uploadLimitMbPerSec},${r.clientServerMs},${r.clientServerMbPerSec},${r.p2pMs},${r.p2pMbPerSec},${r.speedup}`);
    const blob = new Blob([[header, ...lines].join('\n')], { type: 'text/csv;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `benchmark-cs-vs-p2p-${report.fileSizeMb}MB.csv`;
    link.click();
    URL.revokeObjectURL(url);
  };

  const copyMarkdown = async () => {
    if (!report?.rows?.length) return;
    const header = '| Concurrent Peers (N) | File Size | Client-Server Time | Client-Server Speed | P2P Swarm Time | P2P Swarm Speed | Speedup (P2P vs CS) |\n| :---: | :---: | :---: | :---: | :---: | :---: | :---: |';
    const rows = report.rows.map(r => `| ${r.peers} Peer${r.peers > 1 ? 's' : ''} | ${report.fileSizeMb} MB | ${r.clientServerMs.toLocaleString()} ms | ${r.clientServerMbPerSec} MB/s | ${r.p2pMs.toLocaleString()} ms | ${r.p2pMbPerSec} MB/s | **${r.speedup}x** |`);
    try {
      await navigator.clipboard.writeText([header, ...rows].join('\n'));
      setCopiedMd(true);
      setTimeout(() => setCopiedMd(false), 2000);
    } catch { }
  };

  const maxTime = report?.rows?.length ? Math.max(...report.rows.flatMap(r => [r.clientServerMs, r.p2pMs]), 1) : 1;
  const liveMax = liveResult ? Math.max(liveResult.singleSourceMs, liveResult.multiPeerMs, 1) : 1;

  return <section id="benchmark" className="panel benchmark-panel">
    <div className="panel-heading">
      <div className="section-title">
        <span className="title-icon violet"><Icon name="activity" size={18} /></span>
        <h2>Server vs. P2P Speed Benchmark</h2>
        <div className="bench-mode-tabs">
          <button type="button" className={`button small-button ${tab === 'live' ? 'is-mode-active' : ''}`} onClick={() => setTab('live')}>Live Online Peers</button>
          <button type="button" className={`button small-button ${tab === 'lab' ? 'is-mode-active' : ''}`} onClick={() => setTab('lab')}>Scalability Lab (N=1..6)</button>
        </div>
      </div>
      {tab === 'live' ? (
        <div className="benchmark-controls">
          <span className="muted small">{metadata ? `${remoteProviders.length} remote peer${remoteProviders.length === 1 ? '' : 's'} online for ${metadata.fileName}` : 'Select a file in directory'}</span>
          <button type="button" className="button small-button primary" disabled={running || !metadata || remoteProviders.length === 0} onClick={runLiveTest}>
            <Icon name={running ? 'clock' : 'transfer'} size={15} />
            {running ? 'Testing live peers…' : 'Benchmark Selected File'}
          </button>
        </div>
      ) : (
        <div className="benchmark-controls">
          <label className="bench-select">
            <span>File</span>
            <select aria-label="Benchmark file size" value={fileSizeMb} disabled={running} onChange={e => setFileSizeMb(Number(e.target.value))}>
              <option value={2}>2 MB</option>
              <option value={4}>4 MB</option>
              <option value={8}>8 MB</option>
            </select>
          </label>
          <label className="bench-select">
            <span>Node Upload Cap</span>
            <select aria-label="Per-node upload cap" value={uploadLimitMbPerSec} disabled={running} onChange={e => setUploadLimitMbPerSec(Number(e.target.value))}>
              <option value={2}>2 MB/s</option>
              <option value={4}>4 MB/s</option>
              <option value={8}>8 MB/s</option>
            </select>
          </label>
          {report?.rows?.length > 0 && <>
            <button type="button" className="button small-button" disabled={running} onClick={copyMarkdown}>
              <Icon name={copiedMd ? 'check' : 'copy'} size={14} />{copiedMd ? 'Copied Markdown' : 'Copy Markdown'}
            </button>
            <button type="button" className="button small-button" disabled={running} onClick={exportCsv}>
              <Icon name="download" size={14} />Export CSV
            </button>
          </>}
          <button type="button" className="button small-button primary" disabled={running} onClick={runComparison}>
            <Icon name={running ? 'clock' : 'transfer'} size={15} />
            {running ? 'Running N = 1, 2, 4, 6…' : 'Run Comparison'}
          </button>
        </div>
      )}
    </div>

    {tab === 'live' ? (
      liveResult ? <>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>TRANSFER MODE (LIVE PEERS)</th>
                <th>ACTIVE SOURCES</th>
                <th>DOWNLOAD TIME</th>
                <th>VISUAL COMPARISON</th>
                <th>RESULT</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td><strong>1 Source Only (Server-style)</strong><div className="muted small">{liveResult.fileName} ({bytes(liveResult.fileSizeBytes)})</div></td>
                <td className="mono">{liveResult.singleSourcePeer}</td>
                <td className="mono">{liveResult.singleSourceMs.toLocaleString()} ms<div className="muted small">{liveResult.singleSourceMbPerSec} MB/s</div></td>
                <td className="bench-bars-cell">
                  <div className="bench-bar-row"><span className="bench-tag">1 Peer</span><div className="bench-track"><i className="bench-fill-cs" style={{ width: `${Math.max(4, (liveResult.singleSourceMs / liveMax) * 100)}%` }} /></div></div>
                </td>
                <td><span className="policy policy-neutral">Baseline (1.0x)</span></td>
              </tr>
              <tr>
                <td><strong>Parallel Multi-Peer P2P</strong><div className="muted small">{liveResult.totalChunks} verified chunks</div></td>
                <td className="mono">
                  {Object.entries(liveResult.chunksPerPeer || {}).map(([peerName, count]) => `${peerName}: ${count} chunks`).join(' · ') || `${liveResult.activePeerCount} peers`}
                </td>
                <td className="mono teal-text">{liveResult.multiPeerMs.toLocaleString()} ms<div className="muted small">{liveResult.multiPeerMbPerSec} MB/s</div></td>
                <td className="bench-bars-cell">
                  <div className="bench-bar-row"><span className="bench-tag">P2P</span><div className="bench-track"><i className="bench-fill-p2p" style={{ width: `${Math.max(4, (liveResult.multiPeerMs / liveMax) * 100)}%` }} /></div></div>
                </td>
                <td><span className={`policy ${liveResult.speedup >= 1.15 ? '' : 'policy-neutral'}`}>{liveResult.speedup}x faster</span></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div className="benchmark-foot">
          <span><Icon name="info" size={13} />Measured directly against your {liveResult.activePeerCount} currently running remote peer{liveResult.activePeerCount === 1 ? '' : 's'}. Start more peers holding this file to see P2P speedup grow live.</span>
          <span>Measured {time(liveResult.completedAt)}</span>
        </div>
      </> : <div className="empty-inline benchmark-empty">
        <Icon name="activity" size={19} />
        <span>{running ? 'Downloading selected file from 1 peer vs. all online peers in parallel…' : !metadata ? 'Select a file in the File directory above to benchmark your live running peers.' : remoteProviders.length === 0 ? 'This node is the only peer holding this file right now. Open another peer dashboard (e.g. port 8082) to test downloading from your live peers!' : `Ready: click "Benchmark Selected File" to compare downloading "${metadata.fileName}" from 1 peer vs. all ${remoteProviders.length} online peers.`}</span>
      </div>
    ) : (
      report?.rows?.length ? <>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>CONCURRENT PEERS (N)</th>
                <th>CLIENT-SERVER TIME</th>
                <th>P2P SWARM TIME</th>
                <th>VISUAL DISTRIBUTION TIME</th>
                <th>SPEEDUP</th>
              </tr>
            </thead>
            <tbody>
              {report.rows.map(row => (
                <tr key={row.peers}>
                  <td><strong>{row.peers} {row.peers === 1 ? 'Peer' : 'Peers'}</strong><div className="muted small">{report.fileSizeMb} MB · {report.chunkSizeKb} KB chunks</div></td>
                  <td className="mono">{row.clientServerMs.toLocaleString()} ms<div className="muted small">{row.clientServerMbPerSec} MB/s</div></td>
                  <td className="mono teal-text">{row.p2pMs.toLocaleString()} ms<div className="muted small">{row.p2pMbPerSec} MB/s</div></td>
                  <td className="bench-bars-cell">
                    <div className="bench-bar-row"><span className="bench-tag">Server</span><div className="bench-track"><i className="bench-fill-cs" style={{ width: `${Math.max(4, (row.clientServerMs / maxTime) * 100)}%` }} /></div></div>
                    <div className="bench-bar-row"><span className="bench-tag">P2P</span><div className="bench-track"><i className="bench-fill-p2p" style={{ width: `${Math.max(4, (row.p2pMs / maxTime) * 100)}%` }} /></div></div>
                  </td>
                  <td><span className={`policy ${row.speedup >= 1.2 ? '' : 'policy-neutral'}`}>{row.speedup}x faster</span></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="benchmark-foot">
          <span><Icon name="info" size={13} />Self-contained scalability lab: spawns 1 Seeder + N Peer Servents on ephemeral TCP ports ({report.uploadLimitMbPerSec} MB/s cap per node).</span>
          <span>Measured {time(report.completedAt)}</span>
        </div>
      </> : <div className="empty-inline benchmark-empty">
        <Icon name="activity" size={19} />
        <span>{running ? 'Running live TCP Client-Server and P2P Swarm transfers for N = 1, 2, 4, 6 peers (takes ~10–15 seconds)…' : 'Click "Run Comparison" to measure TCP download times between 1 Central Server and a P2P Swarm across N = 1, 2, 4, 6 peers.'}</span>
      </div>
    )}
  </section>;
}

function Console({ events, connection, sequence }) {
  const [paused, setPaused] = useState(false);
  const [captured, setCaptured] = useState([]);
  const [filter, setFilter] = useState('ALL');
  const endRef = useRef(null);
  const visible = (paused ? captured : events).filter(event => filter === 'ALL' || event.type === filter);
  useEffect(() => {
    const container = endRef.current?.parentElement;
    if (!paused && container) container.scrollTop = container.scrollHeight;
  }, [events.length, sequence, paused]);
  return <section id="activity" className="panel console-panel"><div className="panel-heading"><div className="section-title"><span className="title-icon"><Icon name="terminal" size={19} /></span><h2>Node console</h2><span className="console-indicator">{connection === 'live' ? 'Transfer logs' : 'Awaiting connection'}</span></div><div className="console-controls"><select aria-label="Filter console events" value={filter} onChange={event => setFilter(event.target.value)}><option value="ALL">All transfers</option><option value="CHUNK">Received (CHUNK)</option><option value="UPLOAD">Sent (UPLOAD)</option><option value="DOWNLOAD">Status (DOWNLOAD)</option></select><button type="button" className={`icon-button ${paused ? 'is-active' : ''}`} aria-label={paused ? 'Resume console' : 'Pause console'} aria-pressed={paused} onClick={() => { if (!paused) setCaptured(events); setPaused(!paused); }}><Icon name={paused ? 'activity' : 'pause'} size={16} /></button></div></div><div className="console-body" role="log" aria-label="Node event console" aria-live="off">{visible.map(event => <div key={event.sequence} className="console-line"><time>{time(event.time)}</time><span className={`event-type event-${String(event.type).toLowerCase()}`}>{event.type}</span><span>{event.message}</span><span className="event-sequence">#{event.sequence}</span></div>)}{!visible.length && <div className="console-placeholder"><span className="prompt">&gt;</span><span>{events.length ? 'No transfer logs match this filter.' : 'Waiting for file transfers (incoming or outgoing chunks)…'}</span><i /></div>}<div ref={endRef} /></div><div className="console-footer"><span><i className={connection === 'live' ? 'dot teal-dot' : 'dot'} />/topic/node-events</span><span>{paused ? 'Paused' : 'Auto-scroll on'}<b>·</b>Sequence {sequence >= 0 ? sequence : '—'}<b>·</b>Last 250 transfer events</span></div></section>;
}

export function App() {
  const node = useNode();
  const { state, session, initializing, connection, notice, busy } = node;
  const [selectedId, setSelectedId] = useState(null);
  const [selectedChunk, setSelectedChunk] = useState(null);
  const [modal, setModal] = useState(null);
  const [peers, setPeers] = useState([]);
  const [peerLoading, setPeerLoading] = useState(false);
  const [peerRevision, setPeerRevision] = useState(0);
  const [navigation, setNavigation] = useState('Overview');
  const metadata = state.torrents.find(file => file.fileId === selectedId) || state.downloads[selectedId]?.metadata || null;
  const download = state.downloads[selectedId];
  const availability = useAvailability(selectedId, session?.csrfToken, peerRevision, node.handleError);

  useEffect(() => {
    setSelectedId(selectAvailableFile(state.torrents, selectedId));
  }, [state.torrents, selectedId]);
  useEffect(() => { setSelectedChunk(null); }, [selectedId]);
  useEffect(() => {
    setPeers([]);
    if (!selectedId) return;
    let active = true;
    let missing = false;
    const controller = new AbortController();
    const load = async () => {
      if (missing) return;
      setPeerLoading(true);
      try {
        const result = await request(`/swarm/${encodeURIComponent(selectedId)}`, { signal: controller.signal });
        if (active) setPeers(result || []);
      } catch (error) {
        if (active && error.name !== 'AbortError') {
          if (error.status === 404) {
            missing = true;
            setPeers([]);
            node.handleError(new Error('This file is no longer registered on the tracker. Publish it again to restore its swarm.'));
            node.refresh();
          } else node.handleError(error);
        }
      }
      finally { if (active) setPeerLoading(false); }
    };
    load();
    const timer = setInterval(load, 6000);
    return () => { active = false; controller.abort(); clearInterval(timer); };
  }, [selectedId, peerRevision, node.handleError]);

  useEffect(() => {
    const timer = setInterval(() => node.refresh(), 30000);
    return () => clearInterval(timer);
  }, [node.refresh]);

  const downloads = Object.values(state.downloads);
  const verified = downloads.reduce((total, item) => total + (item.chunks || []).filter(chunk => chunk.status === 'COMPLETED').length, 0);
  const active = downloads.filter(item => activeStatuses.has(item.status)).length;
  const heartbeat = state.node?.heartbeat;
  const healthy = heartbeat?.healthy;
  const nodeLabel = state.node?.username || state.node?.peerId || 'Local node';
  const refreshAll = async () => { await node.refresh(); setPeerRevision(value => value + 1); };
  const handleStopSeeding = async (fileId, fileName) => { await node.stopSeeding(fileId, fileName); setPeerRevision(v => v + 1); };
  const handleResumeSeeding = async (fileId, fileName) => { await node.resumeSeeding(fileId, fileName); setPeerRevision(v => v + 1); };
  const handleDeleteLocal = async (fileId, fileName) => { await node.deleteLocalFile(fileId, fileName); setSelectedChunk(null); setPeerRevision(v => v + 1); };
  const navigate = (label, anchor) => { setNavigation(label); document.getElementById(anchor)?.scrollIntoView({ behavior: 'smooth', block: 'start' }); };

  return <div className="app-shell">
    <aside className="sidebar"><a href="#overview" className="brand" aria-label="Swarm home"><span className="brand-mark"><i /><i /><i /><i /></span><span>swarm<span className="brand-period">.</span></span></a><div className="sidebar-section-label">WORKSPACE</div><nav aria-label="Main navigation">{[['Overview', 'grid', 'overview'], ['File directory', 'file', 'directory'], ['Transfers', 'transfer', 'transfers'], ['Network', 'network', 'network'], ['Benchmark', 'activity', 'benchmark'], ['Activity', 'terminal', 'activity']].map(([label, icon, anchor]) => <button type="button" key={label} aria-label={label} className={navigation === label ? 'nav-active' : ''} onClick={() => navigate(label, anchor)}><Icon name={icon} size={19} /><span>{label}</span>{label === 'Transfers' && active > 0 && <b>{active}</b>}</button>)}</nav><div className="sidebar-bottom"><div className="local-badge"><span><Icon name="shield" size={19} /></span><div><strong>Local. Distributed.</strong><p>Your files. Your network.</p></div></div><div className="build-label"><i className="dot teal-dot" />PEER-TO-PEER CONSOLE <span>v1.0</span></div></div></aside>
    <div className="main-shell"><header className="topbar"><div className="breadcrumb">Workspace<Icon name="arrow" size={13} /><strong>{navigation}</strong></div><div className="topbar-right"><span className={`connection-pill ${connection === 'live' ? 'connected' : ''}`}><i />{({ live: 'Live connection', connecting: 'Connecting', syncing: 'Syncing snapshot', reconnecting: 'Reconnecting', offline: 'Not connected' })[connection]}</span><span className="topbar-divider" /><div className="account"><span className="account-avatar">{nodeLabel.slice(0, 1).toUpperCase()}</span><div><strong>{nodeLabel}</strong><span>Peer node · {state.node?.webPort || location.port || '80'}</span></div></div></div></header>
      <main id="overview"><div className="page-heading"><div><div className="eyebrow"><span className="mini-line" />DISTRIBUTED BY DESIGN</div><h1>Your swarm, <span>in sync.</span></h1><p>A clear view of your files, peers, and every chunk in between.</p></div><div className="heading-actions"><button type="button" className="button" onClick={refreshAll} disabled={!state.snapshotReady}><Icon name="refresh" size={16} />Refresh</button><button type="button" className="button primary" onClick={() => setModal('publish')}><Icon name="plus" size={18} />Publish file</button></div></div>
        {notice && <div className={`notice notice-${notice.kind}`} role={notice.kind === 'error' ? 'alert' : 'status'}><Icon name={notice.kind === 'error' ? 'info' : 'check'} size={18} /><span>{notice.text}</span><button type="button" className="icon-button" aria-label="Dismiss notification" onClick={node.dismissNotice}><Icon name="close" size={16} /></button></div>}
        <div className="node-strip"><span className="node-chip"><Icon name="network" size={16} /><strong>{nodeLabel}</strong><code title={state.node?.peerId}>{short(state.node?.peerId)}</code></span><span><i className={`dot ${healthy ? 'teal-dot' : 'amber-dot'}`} /><span title={`${state.node?.trackerUrl || 'Tracker'}\nLast successful heartbeat: ${date(heartbeat?.lastSuccess)}${heartbeat?.error ? `\n${heartbeat.error}` : ''}`}>{healthy ? 'Tracker heartbeat healthy' : 'Awaiting tracker heartbeat'}</span></span><span className="node-port"><span>TCP</span><code>{state.node?.tcpPort || '—'}</code><span className="node-strip-divider" /><span>WEB</span><code>{state.node?.webPort || location.port || '—'}</code></span></div>
        <section className="stats-grid" aria-label="Node statistics">{[
          ['Available files', state.torrents.length, 'In the tracker directory', 'file', 'violet'],
          ['Connected peers', peers.length, metadata ? 'In the selected swarm' : 'Select a file to discover', 'network', 'teal'],
          ['Verified chunks', verified, 'SHA-256 integrity checked', 'shield', 'blue'],
          ['Active transfers', active, active ? 'Chunks are on the move' : 'Ready when you are', 'transfer', 'amber'],
        ].map(([label, value, caption, icon, color]) => <article className="stat-card" key={label}><div><span>{label}</span><span className={`stat-icon ${color}`}><Icon name={icon} size={19} /></span></div><strong>{initializing ? '—' : value.toLocaleString()}</strong><p><i className={`dot ${color === 'teal' || color === 'blue' ? 'teal-dot' : ''}`} />{caption}</p></article>)}</section>
        <div className="workspace-grid"><Directory torrents={state.torrents} downloads={state.downloads} selectedId={selectedId} setSelectedId={setSelectedId} onPublish={() => setModal('publish')} refresh={refreshAll} initializing={initializing} /><ChunkMatrix metadata={metadata} download={download} peers={peers} node={state.node} selectedChunk={selectedChunk} setSelectedChunk={setSelectedChunk} busy={busy} startDownload={node.startDownload} cancelDownload={node.cancelDownload} onStopSeeding={handleStopSeeding} onResumeSeeding={handleResumeSeeding} onDeleteLocal={handleDeleteLocal} connection={connection} availability={availability} /></div>
        <PeerTable peers={peers} metadata={metadata} node={state.node} loading={peerLoading} onRefresh={() => setPeerRevision(value => value + 1)} />
        <BenchmarkPanel metadata={metadata} peers={peers} node={state.node} onError={node.handleError} />
        <Console events={state.events} connection={connection} sequence={state.sequence} />
        <footer className="page-footer"><span><span className="footer-brand">swarm.</span> Small pieces. Stronger together.</span><span><Icon name="shield" size={13} />SHA-256 verified transfers<span className="footer-dot">·</span>Running on your machine</span></footer>
      </main></div>
    {modal === 'publish' && <PublishModal onClose={() => setModal(null)} publish={node.publish} busy={busy} onPublished={setSelectedId} error={notice?.kind === 'error' ? notice.text : null} />}
  </div>;
}
