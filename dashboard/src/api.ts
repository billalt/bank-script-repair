export type Session={authenticated:boolean;role?:'operator'|'reviewer'};
let csrf='';
export async function api<T=any>(path:string,init:RequestInit={}):Promise<T>{
 const headers=new Headers(init.headers); if(init.body)headers.set('Content-Type','application/json'); if(csrf&&init.method&&init.method!=='GET')headers.set('X-CSRF-Token',csrf);
 const r=await fetch(path,{...init,headers,credentials:'same-origin'}); if(!r.ok){const e:any=new Error(r.status===409?'State changed. Reload and inspect the current candidate before deciding.':`Request failed (${r.status})`);e.status=r.status;throw e;} if(r.status===204)return undefined as T; const type=r.headers.get('content-type')||''; return (type.includes('json')?r.json():r.text()) as Promise<T>;
}
export async function login(username:string,password:string){const x=await api<{csrf:string;role:'operator'|'reviewer'}>('/api/login',{method:'POST',body:JSON.stringify({username,password})});csrf=x.csrf;return x;}
export function setCsrf(x:string){csrf=x;}
