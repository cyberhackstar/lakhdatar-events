export interface GateSnapshot {
  lease:string; lane:number; lanes:number; issuedAt:string; expiresAt:string; roster:string[];
}
export interface QueuedScan {
  key:string; scope:string; lease:string; ticketId:string; scanId:string;
  proof:string; elapsedMs:number; conflict?:string;
}

export async function digest(value:string) {
  const bytes=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(value));
  return btoa(String.fromCharCode(...new Uint8Array(bytes))).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'');
}

export function targetLane(ticketId:string,lanes:number) {
  return parseInt(ticketId.slice(0,2),16)%lanes+1;
}

export class GateRoster {
  private hashes:Set<string>;
  private received=performance.now();
  private wall=Date.now();
  private ttl:number;

  constructor(readonly snapshot:GateSnapshot,roundTrip:number) {
    this.hashes=new Set(snapshot.roster);
    this.ttl=Math.min(300000,Date.parse(snapshot.expiresAt)-Date.parse(snapshot.issuedAt))-roundTrip;
  }
  elapsed() { return Math.ceil(Math.max(performance.now()-this.received,Date.now()-this.wall)); }
  remaining() { return Math.max(0,this.ttl-this.elapsed()); }
  forget(token:string) {
    return this.proof(token).then(async proof=>this.hashes.delete(await digest(proof)));
  }
  private async proof(token:string) {
    return digest(this.snapshot.lease+':'+await digest(token));
  }
  async verify(token:string,scope:string):Promise<QueuedScan|string> {
    if (!(this.remaining()>0)) return 'Offline list expired. Reconnect before admitting anyone.';
    const match=/^LK1\.([a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})\.[a-zA-Z0-9_-]{43}$/.exec(token);
    if (!match) return 'Invalid ticket format.';
    const ticketId=match[1];
    const {lane,lanes,lease}=this.snapshot;
    const target=targetLane(ticketId,lanes);
    if (target!==lane) return 'Send to offline lane '+target+'. Do not admit here.';
    const proof=await this.proof(token);
    if (!this.hashes.has(await digest(proof))) return 'Ticket already scanned or absent from this list. Verify online.';
    if (!(this.remaining()>0)) return 'Offline list expired. Reconnect before admitting anyone.';
    return {key:scope+':'+ticketId,scope,lease,ticketId,proof,elapsedMs:this.elapsed(),scanId:crypto.randomUUID()};
  }
}

// Resolve only after commit. A unique key also rejects a second scan in another tab.
async function transaction<T>(mode:IDBTransactionMode,run:(store:IDBObjectStore)=>IDBRequest<T>):Promise<T> {
  const db=await new Promise<IDBDatabase>((resolve,reject)=>{
    const open=indexedDB.open('neelaEvents-gate',1);
    open.onupgradeneeded=()=>open.result.createObjectStore('queue',{keyPath:'key'}).createIndex('scope','scope');
    open.onerror=()=>reject(open.error);
    open.onsuccess=()=>resolve(open.result);
  });
  try {
    return await new Promise<T>((resolve,reject)=>{
      const tx=db.transaction('queue',mode);
      const request=run(tx.objectStore('queue'));
      tx.oncomplete=()=>resolve(request.result);
      tx.onabort=()=>reject(tx.error);
    });
  } finally { db.close(); }
}

export const queue={
  list:(scope:string):Promise<QueuedScan[]>=>transaction('readonly',store=>store.index('scope').getAll(scope)),
  add:(item:QueuedScan)=>transaction('readwrite',store=>store.add(item)),
  conflict:(item:QueuedScan,conflict:string)=>transaction('readwrite',store=>store.put({...item,conflict})),
  remove:(key:string)=>transaction('readwrite',store=>store.delete(key))
};
