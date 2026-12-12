const paths = {
  patchbay: 'M4 6h5c5 0 1 12 6 12h5M4 18h3c5 0 5-12 10-12h3M17 3l3 3-3 3M17 15l3 3-3 3',
  chat: 'M20 13a4 4 0 0 1-4 4H9l-5 4V7a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4zM8 8h8M8 12h5',
  activity: 'M3 12h4l3-8 4 16 3-8h4',
  headset: 'M3 15v-3a9 9 0 0 1 18 0v5a4 4 0 0 1-4 4h-4M3 12h4v6H5a2 2 0 0 1-2-2zM21 12h-4v6h3',
  ticket: 'M3 5h18v5a2 2 0 0 0 0 4v5H3v-5a2 2 0 0 0 0-4zM14 5v3m0 3v2m0 3v3',
  bot: 'M12 3v4m-1-4h2M4 11a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4v5a4 4 0 0 1-4 4H8a4 4 0 0 1-4-4zM2 12v3m20-3v3M9 12v2m6-2v2m-5 3h4',
  send: 'M3 3l18 9-18 9 3-9zM6 12h15',
  stop: 'M6 6h12v12H6z',
  down: 'M12 4v16m-7-7 7 7 7-7',
  fill: 'M19 5v8a2 2 0 0 1-2 2H4m5-5-5 5 5 5',
  refund: 'M3 5v6h6M3 11a9 9 0 1 1 2 7M12 8v5l3 2',
  document: 'M5 3h10l4 4v14H5zM14 3v5h5M9 12h6m-6 4h4',
  close: 'M6 6l12 12M18 6 6 18',
  external: 'M13 4h7v7m0-7L10 14M9 5H5a1 1 0 0 0-1 1v13a1 1 0 0 0 1 1h13a1 1 0 0 0 1-1v-4',
}

export function Icon({ name, size = 18 }: { name: keyof typeof paths; size?: number }) {
  return (
    <svg aria-hidden="true" width={size} height={size} viewBox="0 0 24 24" fill="none"
      stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
      <path d={paths[name]} />
    </svg>
  )
}
