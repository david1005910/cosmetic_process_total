'use client';

import React, { useEffect, useState } from 'react';
import {
  LineChart,
  Line,
  XAxis,
  YAxis,
  CartesianGrid,
  Tooltip,
  Legend,
  ReferenceLine,
  ResponsiveContainer
} from 'recharts';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { Badge } from '@/components/ui/badge';
import { AlertTriangle, CheckCircle, TrendingUp, TrendingDown } from 'lucide-react';

interface SPCData {
  timestamp: string;
  value: number;
  ucl: number;
  lcl: number;
  mean: number;
  warning_ucl: number;
  warning_lcl: number;
}

interface SPCMetrics {
  cp: number;
  cpk: number;
  mean: number;
  stddev: number;
  out_of_control: number;
  western_electric_violations: string[];
}

export default function SPCChart() {
  const [metric, setMetric] = useState('dispense_volume');
  const [timeRange, setTimeRange] = useState('8h');
  const [data, setData] = useState<SPCData[]>([]);
  const [metrics, setMetrics] = useState<SPCMetrics | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    fetchSPCData();
    const interval = setInterval(fetchSPCData, 30000);
    return () => clearInterval(interval);
  }, [metric, timeRange]);

  const fetchSPCData = async () => {
    try {
      const response = await fetch(
        `/api/mes/spc?metric=${metric}&range=${timeRange}`
      );
      const result = await response.json();
      setData(result.data);
      setMetrics(result.metrics);
      setLoading(false);
    } catch (error) {
      console.error('Failed to fetch SPC data:', error);
    }
  };

  const getMetricLabel = (metric: string) => {
    const labels: Record<string, string> = {
      dispense_volume: 'Dispense Volume (ml)',
      cap_torque: 'Cap Torque (N·m)',
      plasma_dose: 'Plasma Dose (J/cm²)',
      tact_time: 'Tact Time (s)'
    };
    return labels[metric] || metric;
  };

  const getControlStatus = () => {
    if (!metrics) return 'unknown';
    if (metrics.out_of_control > 0) return 'alert';
    if (metrics.western_electric_violations.length > 0) return 'warning';
    return 'ok';
  };

  const formatCpk = (cpk: number) => {
    if (cpk >= 1.33) return { value: cpk.toFixed(2), color: 'text-green-600', label: 'Excellent' };
    if (cpk >= 1.0) return { value: cpk.toFixed(2), color: 'text-yellow-600', label: 'Acceptable' };
    return { value: cpk.toFixed(2), color: 'text-red-600', label: 'Poor' };
  };

  if (loading) {
    return (
      <div className="animate-pulse">
        <Card>
          <CardHeader>
            <div className="h-8 bg-gray-200 rounded w-1/4"></div>
          </CardHeader>
          <CardContent>
            <div className="h-96 bg-gray-100 rounded"></div>
          </CardContent>
        </Card>
      </div>
    );
  }

  const cpkInfo = metrics ? formatCpk(metrics.cpk) : null;
  const status = getControlStatus();

  return (
    <Card>
      <CardHeader className="flex flex-row items-center justify-between">
        <CardTitle className="text-2xl font-bold">Statistical Process Control</CardTitle>
        <div className="flex gap-2">
          <Select value={metric} onValueChange={setMetric}>
            <SelectTrigger className="w-40">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="dispense_volume">Dispense Volume</SelectItem>
              <SelectItem value="cap_torque">Cap Torque</SelectItem>
              <SelectItem value="plasma_dose">Plasma Dose</SelectItem>
              <SelectItem value="tact_time">Tact Time</SelectItem>
            </SelectContent>
          </Select>
          <Select value={timeRange} onValueChange={setTimeRange}>
            <SelectTrigger className="w-24">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              <SelectItem value="1h">1 Hour</SelectItem>
              <SelectItem value="8h">8 Hours</SelectItem>
              <SelectItem value="24h">24 Hours</SelectItem>
              <SelectItem value="7d">7 Days</SelectItem>
            </SelectContent>
          </Select>
        </div>
      </CardHeader>
      <CardContent>
        <div className="grid grid-cols-5 gap-4 mb-6">
          <div className="bg-gray-50 p-3 rounded">
            <div className="text-sm text-gray-600">Process Mean</div>
            <div className="text-xl font-semibold">
              {metrics?.mean.toFixed(3)}
            </div>
          </div>
          <div className="bg-gray-50 p-3 rounded">
            <div className="text-sm text-gray-600">Std Dev (σ)</div>
            <div className="text-xl font-semibold">
              {metrics?.stddev.toFixed(3)}
            </div>
          </div>
          <div className="bg-gray-50 p-3 rounded">
            <div className="text-sm text-gray-600">Cp</div>
            <div className="text-xl font-semibold">
              {metrics?.cp.toFixed(2)}
            </div>
          </div>
          <div className="bg-gray-50 p-3 rounded">
            <div className="text-sm text-gray-600">Cpk</div>
            <div className={`text-xl font-semibold ${cpkInfo?.color}`}>
              {cpkInfo?.value}
              <Badge variant="outline" className="ml-2 text-xs">
                {cpkInfo?.label}
              </Badge>
            </div>
          </div>
          <div className="bg-gray-50 p-3 rounded">
            <div className="text-sm text-gray-600">Status</div>
            <div className="flex items-center gap-2">
              {status === 'ok' ? (
                <>
                  <CheckCircle className="w-5 h-5 text-green-600" />
                  <span className="text-green-600 font-semibold">In Control</span>
                </>
              ) : status === 'warning' ? (
                <>
                  <AlertTriangle className="w-5 h-5 text-yellow-600" />
                  <span className="text-yellow-600 font-semibold">Warning</span>
                </>
              ) : (
                <>
                  <AlertTriangle className="w-5 h-5 text-red-600" />
                  <span className="text-red-600 font-semibold">Out of Control</span>
                </>
              )}
            </div>
          </div>
        </div>

        <ResponsiveContainer width="100%" height={400}>
          <LineChart data={data} margin={{ top: 5, right: 30, left: 20, bottom: 5 }}>
            <CartesianGrid strokeDasharray="3 3" stroke="#e0e0e0" />
            <XAxis 
              dataKey="timestamp" 
              tick={{ fontSize: 12 }}
              tickFormatter={(value) => new Date(value).toLocaleTimeString()}
            />
            <YAxis 
              domain={['dataMin - 0.1', 'dataMax + 0.1']}
              tick={{ fontSize: 12 }}
            />
            <Tooltip 
              labelFormatter={(value) => new Date(value).toLocaleString()}
              formatter={(value: number) => value.toFixed(3)}
            />
            <Legend />
            
            {/* Control Limits */}
            <ReferenceLine 
              y={data[0]?.ucl} 
              stroke="#ef4444" 
              strokeDasharray="5 5" 
              label="UCL"
            />
            <ReferenceLine 
              y={data[0]?.lcl} 
              stroke="#ef4444" 
              strokeDasharray="5 5" 
              label="LCL"
            />
            <ReferenceLine 
              y={data[0]?.warning_ucl} 
              stroke="#f59e0b" 
              strokeDasharray="3 3" 
              strokeOpacity={0.5}
            />
            <ReferenceLine 
              y={data[0]?.warning_lcl} 
              stroke="#f59e0b" 
              strokeDasharray="3 3" 
              strokeOpacity={0.5}
            />
            <ReferenceLine 
              y={data[0]?.mean} 
              stroke="#10b981" 
              strokeWidth={2}
              label="CL"
            />
            
            {/* Data Line */}
            <Line 
              type="monotone" 
              dataKey="value" 
              stroke="#3b82f6" 
              strokeWidth={2}
              dot={{ r: 3 }}
              activeDot={{ r: 5 }}
              name={getMetricLabel(metric)}
            />
          </LineChart>
        </ResponsiveContainer>

        {metrics?.western_electric_violations && metrics.western_electric_violations.length > 0 && (
          <div className="mt-4 p-4 bg-yellow-50 rounded-lg">
            <div className="flex items-center gap-2 mb-2">
              <AlertTriangle className="w-5 h-5 text-yellow-600" />
              <span className="font-semibold text-yellow-800">
                Western Electric Rule Violations
              </span>
            </div>
            <ul className="list-disc list-inside text-sm text-yellow-700">
              {metrics.western_electric_violations.map((violation, idx) => (
                <li key={idx}>{violation}</li>
              ))}
            </ul>
          </div>
        )}
      </CardContent>
    </Card>
  );
}