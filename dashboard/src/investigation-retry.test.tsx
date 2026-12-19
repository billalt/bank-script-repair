import {cleanup,fireEvent,render,screen,waitFor} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import {afterEach,expect,it,vi} from 'vitest';
import App from './ui';

const fixture=vi.hoisted(()=>({calls:[] as any[],finish:undefined as undefined|(()=>void),state:'EXPIRED',reason:undefined as string|undefined,hasRetry:false,coding:false,childState:'QUEUED',childReason:undefined as string|undefined,turns:[] as any[]}));
const incident='11111111-1111-1111-1111-111111111111';
const expired='22222222-2222-2222-2222-222222222222';
vi.mock('./api',()=>({
 api:(path:string,init:any={})=>{
  if(path==='/api/session')return Promise.resolve({authenticated:true,role:'operator',csrf:'csrf'});
  if(path.startsWith('/api/reports/incidents?'))return Promise.resolve({items:[],total:0});
  if(path===`/api/reports/incidents/${incident}`){const root={job:'11111111-1111-1111-1111-111111111112',state:'COMPLETED',findings:{disposition:'FINDINGS'},model:'gpt-6.2-sol',createdAt:'2026-12-12T09:00:00Z'};const child={job:expired,state:fixture.state,reason:fixture.reason,parentInvestigation:root.job,model:'gpt-6.2-sol',createdAt:'2026-12-12T10:00:00Z'};return Promise.resolve({incident:{id:incident,bank:'mock-bank',operation:'LOGIN',status:'NEEDS_REVIEW',evidence:[]},diagnosis:{investigations:fixture.coding?[root,child]:[{job:expired,state:fixture.state,reason:fixture.reason,model:'gpt-6.2-sol',createdAt:'2026-12-12T10:00:00Z'},...(fixture.hasRetry?[{job:'44444444-4444-4444-4444-444444444444',state:fixture.childState,reason:fixture.childReason,retryOf:expired,model:'gpt-6.2-sol'}]:[])],modelTurns:fixture.turns}})}
  if(path===`/api/reports/incidents/${incident}/timeline`)return Promise.resolve({events:[]});
  if(path.includes('/retry')){fixture.calls.push({path,body:JSON.parse(init.body)});return new Promise(resolve=>{fixture.finish=()=>resolve({job:'33333333-3333-3333-3333-333333333333'})})}
  return Promise.resolve({});
 },login:async()=>({}),setCsrf:()=>{}
}));
afterEach(()=>{cleanup();fixture.calls=[];fixture.finish=undefined;fixture.state='EXPIRED';fixture.reason=undefined;fixture.hasRetry=false;fixture.coding=false;fixture.childState='QUEUED';fixture.childReason=undefined;fixture.turns=[];window.history.replaceState(null,'','/')});

it.each(['EXPIRED','ABSTAINED'])('lets an operator retry a %s root attempt with an idempotency request and prevents duplicate submissions',async(state)=>{
 fixture.state=state;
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

it('does not offer a second retry when the abstained attempt already has a successor',async()=>{
 fixture.state='ABSTAINED';fixture.hasRetry=true;
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 await screen.findByRole('heading',{name:'ABSTAINED'});
 expect(screen.queryByRole('button',{name:'Retry investigation'})).toBeNull();
});

it('offers an explicit retry for a context-limit attempt',async()=>{
 fixture.state='BLOCKED';fixture.reason='CONTEXT_LIMIT';
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 expect(await screen.findByRole('button',{name:'Retry investigation'})).toBeEnabled();
 cleanup();fixture.turns=[{job:expired,step:7,settledAt:null}];
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 await screen.findByRole('heading',{name:'BLOCKED'});
 expect(screen.queryByRole('button',{name:'Retry investigation'})).toBeNull();
});

it('offers legacy WORKER_LIMIT only below ten settled turns',async()=>{
 fixture.state='BLOCKED';fixture.reason='WORKER_LIMIT';
 fixture.turns=Array.from({length:7},(_,step)=>({job:expired,step:step+1,settledAt:'2026-12-12T10:00:00Z'}));
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 const renderApp=()=>render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 renderApp();fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 expect(await screen.findByRole('button',{name:'Retry investigation'})).toBeEnabled();
 cleanup();fixture.turns=Array.from({length:10},(_,step)=>({job:expired,step:step+1,settledAt:'2026-12-12T10:00:00Z'}));
 renderApp();fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 await screen.findByRole('heading',{name:'BLOCKED'});
 expect(screen.queryByRole('button',{name:'Retry investigation'})).toBeNull();
});

it('allows retrying the latest terminal successor but not its ancestor',async()=>{
 fixture.state='BLOCKED';fixture.reason='CONTEXT_LIMIT';fixture.hasRetry=true;
 fixture.childState='BLOCKED';fixture.childReason='CONTEXT_LIMIT';
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 const retry=await screen.findByRole('button',{name:'Retry investigation'});
 fireEvent.click(retry);
 await waitFor(()=>expect(fixture.calls).toHaveLength(1));
 expect(fixture.calls[0].path).toBe('/api/investigations/44444444-4444-4444-4444-444444444444/retry');
});

it('does not offer retries for unsupported blocked reasons',async()=>{
 fixture.state='BLOCKED';fixture.reason='CORRECTION_EXHAUSTED';
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 await screen.findByRole('heading',{name:'BLOCKED'});
 expect(screen.queryByRole('button',{name:'Retry investigation'})).toBeNull();
});

it('offers a manual coding retry from accepted findings without retrying investigation',async()=>{
 fixture.coding=true;fixture.state='ABSTAINED';
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 const retry=await screen.findByRole('button',{name:'Retry coding agent'});
 fireEvent.click(retry);
 await waitFor(()=>expect(fixture.calls).toHaveLength(1));
 expect(fixture.calls[0].path).toBe(`/api/investigations/coding/${expired}/retry`);
 expect(fixture.calls[0].body.requestId).toMatch(/^[0-9a-f-]{36}$/i);
 expect(retry).toBeDisabled();
 fixture.finish?.();
});

it('shows sanitized provider diagnostics and requires explicit readiness before retrying a settled provider failure',async()=>{
 fixture.state='BLOCKED';fixture.reason='PROVIDER_FAILED';
 fixture.turns=[{job:expired,step:2,settledAt:'2026-12-12T10:00:01Z',outcome:'PROVIDER_FAILED',diagnostic:'PROVIDER_HTTP_TERMINAL',providerStatus:null}];
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 expect(await screen.findByText(/Unknown \(not recorded\)/)).toBeTruthy();
 expect(screen.getByText(/PROVIDER_HTTP_TERMINAL/)).toBeTruthy();
 expect(screen.queryByRole('button',{name:'Retry investigation'})).toBeNull();
 fireEvent.click(screen.getByRole('button',{name:'Confirm provider remediation'}));
 const retry=screen.getByRole('button',{name:'Retry investigation'});
 fireEvent.click(retry);
 await waitFor(()=>expect(fixture.calls).toHaveLength(1));
 expect(fixture.calls[0].body.providerReady).toBe(true);
 expect(retry).toBeDisabled();
 fixture.finish?.();
});

it.each(['TOOL_DECISION_INVALID','REPAIR_AUTHORIZATION_DENIED'])(
 'uses the terminal diagnostic to gate an invalid-output coding retry (%s)',async(diagnostic)=>{
 fixture.coding=true;fixture.state='BLOCKED';fixture.reason='INVALID_OUTPUT';
 fixture.turns=[{job:expired,step:1,settledAt:'2026-12-19T18:55:14Z',outcome:'INVALID_OUTPUT',diagnostic}];
 window.history.replaceState(null,'',`/#/incidents/${incident}`);
 render(<QueryClientProvider client={new QueryClient({defaultOptions:{queries:{retry:0}}})}><App/></QueryClientProvider>);
 fireEvent.click(await screen.findByRole('tab',{name:'Investigation'}));
 await screen.findByText(`Decision diagnostic: ${diagnostic}`);
 expect(screen.queryByRole('button',{name:'Retry coding agent'})).toBeNull();
 if(diagnostic==='REPAIR_AUTHORIZATION_DENIED'){
  expect(screen.queryByRole('button',{name:'Confirm coding worker readiness'})).toBeNull();
  return;
 }
 fireEvent.click(screen.getByRole('button',{name:'Confirm coding worker readiness'}));
 fireEvent.click(screen.getByRole('button',{name:'Retry coding agent'}));
 await waitFor(()=>expect(fixture.calls).toHaveLength(1));
 expect(fixture.calls[0].path).toBe(`/api/investigations/coding/${expired}/retry`);
 expect(fixture.calls[0].body.providerReady).toBe(true);
 fixture.finish?.();
});
