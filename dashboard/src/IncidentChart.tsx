import {Bar,BarChart,CartesianGrid,ResponsiveContainer,Tooltip,XAxis,YAxis} from 'recharts';
export default function IncidentChart({data}:{data:Array<{status:string;count:number}>}){
 return <ResponsiveContainer width="100%" height={210}><BarChart data={data}><CartesianGrid stroke="#27364b" strokeDasharray="3 3"/><XAxis dataKey="status" stroke="#91a0b4" tick={{fontSize:10}}/><YAxis allowDecimals={false} stroke="#91a0b4" tick={{fontSize:10}}/><Tooltip/><Bar dataKey="count" fill="#4e9bfa" radius={[4,4,0,0]}/></BarChart></ResponsiveContainer>;
}
