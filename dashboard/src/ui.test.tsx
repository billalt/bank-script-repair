import {afterEach,describe,expect,it,vi} from 'vitest';
import {cleanup,fireEvent,render,screen} from '@testing-library/react';
import {QueryClient,QueryClientProvider} from '@tanstack/react-query';
import App from './ui';
vi.mock('./api',()=>({api:async(path:string)=>{
 if(path==='/api/scripts')return [{bankId:'synthetic',scriptVersion:'v1',isDefault:true,artifactDigest:'digest'}];
 if(path==='/api/session')return {authenticated:true,role:'reviewer',csrf:'test-csrf'};
 if(path.startsWith('/api/reports/incidents?'))return {items:[{incident:'11111111-1111-1111-1111-111111111111',operationalId:'INC000000001',bank:'synthetic',operation:'LOGIN',status:'NEEDS_REVIEW',detectedAt:'2026-01-01'}],total:1};
 if(['/api/reports/incidents/11111111-1111-1111-1111-111111111111','/api/reports/incidents/INC000000001'].includes(path))return {incident:{id:'11111111-1111-1111-1111-111111111111',evidence:[{id:'22222222-2222-2222-2222-222222222222:1',runId:'22222222-2222-2222-2222-222222222222',observation:1,observedAt:'2026-01-01',sha256:'a'.repeat(64)}]}};
 if(path.endsWith('/html'))return '<img src=x onerror=alert(1)>';
 if(path.includes('/evidence/'))return {status:'available',contentSha256:'a'.repeat(64)};
 if(path==='/api/reports/usage')return {dispatches:2,inputTokens:12,outputTokens:4,reservedMicrodollars:500,estimatedInferenceCostUsd:null,actualApiChargesUsd:null,providerProvenance:'NOT_RECORDED'};
 return {authenticated:true};
},login:async()=>({csrf:'x',role:'reviewer'}),setCsrf:()=>{}}));
afterEach(()=>{cleanup();window.history.replaceState(null,'','/')});
function renderApp(){const q=new QueryClient({defaultOptions:{queries:{retry:0}}});return render(<QueryClientProvider client={q}><App/></QueryClientProvider>)}
describe('dashboard',()=>{
 it('maps the reporting incident key and keeps reserved accounting distinct from actual charges',async()=>{renderApp();expect(await screen.findByRole('heading',{name:'Overview'})).toBeInTheDocument();expect(await screen.findByText('$0.0005')).toBeInTheDocument();expect(screen.getAllByText('Unavailable').length).toBeGreaterThan(0);expect(screen.getByText(/not charges/i)).toBeInTheDocument();fireEvent.click(await screen.findByText('INC000000001'));expect(await screen.findByRole('tab',{name:'Summary'})).toBeInTheDocument();expect(await screen.findByRole('button',{name:'Back to incidents'})).toBeInTheDocument()});
 it('navigates to compact incidents and renders empty-safe filters',async()=>{renderApp();fireEvent.click(await screen.findByRole('button',{name:/Incidents/}));expect(await screen.findByText(/Incident list/)).toBeInTheDocument();expect(screen.getByLabelText('Status filter')).toBeInTheDocument();expect(await screen.findByText(/synthetic · LOGIN/)).toBeInTheDocument();expect(screen.queryByText('Select an incident to inspect its persisted report.')).not.toBeInTheDocument()});
 it('renders untrusted HTML as inert escaped text',async()=>{const {container}=renderApp();fireEvent.click(await screen.findByRole('button',{name:/Evidence/}));fireEvent.change(screen.getByLabelText('Incident ID'),{target:{value:'11111111-1111-1111-1111-111111111111'}});fireEvent.click(screen.getByRole('button',{name:'Load evidence'}));fireEvent.click(await screen.findByText(/22222222-2222-2222-2222-222222222222:1/));expect(await screen.findByText('<img src=x onerror=alert(1)>')).toBeInTheDocument();expect(container.querySelector('img')).toBeNull()});
 it('switches between the preserved dark and accessible light themes',async()=>{const {container}=renderApp();await screen.findByRole('heading',{name:'Overview'});expect(container.querySelector('.app.dark')).not.toBeNull();fireEvent.click(screen.getByRole('button',{name:'Toggle theme'}));expect(container.querySelector('.app.light')).not.toBeNull();fireEvent.click(screen.getByRole('button',{name:'Toggle theme'}));expect(container.querySelector('.app.dark')).not.toBeNull()});
});
