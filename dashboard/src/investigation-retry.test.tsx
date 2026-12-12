import {cleanup,fireEvent,render,screen,waitFor} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,expect,it,vi} from 'vitest';
import App from './ui';

const fixture=vi.hoisted(()=>({calls:[] as any[],finish:undefined as undefined|(()=>void)}));
const incident='11111111-1111-1111-1111-111111111111';
const expired='22222222-2222-2222-2222-222222222222';
vi.mock('./api',()=>({
 api:(path:string,init:any={})=>{
  if(path==='/api/session')return Promise.resolve({authenticated:true,role:'operator',csrf:'csrf'});
  if(path.startsWith('/api/reports/incidents?'))return Promise.resolve({items:[],total:0});
  if(path===`/api/reports/incidents/${incident}`)return Promise.resolve({incident:{id:incident,bank:'mock-bank',operation:'LOGIN',status:'NEEDS_REVIEW',evidence:[]},diagnosis:{investigations:[{job:expired,state:'EXPIRED',model:'gpt-6.2-sol',createdAt:'2026-12-12T10:00:00Z'}],modelTurns:[]}});
  if(path===`/api/reports/incidents/${incident}/timeline`)return Promise.resolve({events:[]});
  if(path===`/api/investigations/${expired}/retry`){fixture.calls.push({path,body:JSON.parse(init.body)});return new Promise(resolve=>{fixture.finish=()=>resolve({job:'33333333-3333-3333-3333-333333333333'})})}
  return Promise.resolve({});
 },login:async()=>({}),setCsrf:()=>{}
}));
afterEach(()=>{cleanup();fixture.calls=[];fixture.finish=undefined;window.history.replaceState(null,'','/')});

it('lets an operator retry one expired attempt with an idempotency request and prevents duplicate submissions',async()=>{
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 const retry=await screen.findByRole('button',{name:'Retry investigation'});
 fireEvent.click(retry);
 await waitFor(()=>expect(fixture.calls).toHaveLength(1));
 expect(fixture.calls[0].path).toBe(`/api/investigations/${expired}/retry`);
 expect(fixture.calls[0].body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
 expect(retry).toBeDisabled();
 fireEvent.click(retry);
 expect(fixture.calls).toHaveLength(1);
 fixture.finish?.();
});
