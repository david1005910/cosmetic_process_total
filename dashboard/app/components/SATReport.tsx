'use client';

import React, { useEffect, useState } from 'react';
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import { Progress } from '@/components/ui/progress';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow
} from '@/components/ui/table';
import {
  BarChart,
  Bar,
  XAxis,
  YAxis,
  CartesianGrid,
  Tooltip,
  Legend,
  ResponsiveContainer,
  PieChart,
  Pie,
  Cell
} from 'recharts';
import { Download, CheckCircle, XCircle, Clock, TrendingUp, AlertCircle } from 'lucide-react';

interface SATMetrics {
  availability: number;
  performance: number;
  quality: number;
  oee: number;
  sat_score: number;
  threshold: number;
  passed: boolean;
  period_start: string;
  period_end: string;
}

interface DowntimeEvent {
  category: string;
  duration_minutes: number;
  count: number;
  impact_pct: number;
}

interface RejectionReason {
  reason: string;
  count: number;
  percentage: number;
}

interface SATReportData {
  metrics: SATMetrics;
  downtime_breakdown: DowntimeEvent[];
  rejection_breakdown: RejectionReason[];
  hourly_availability: Array<{
    hour: string;
    availability: number;
  }>;
  categories_included: string[];
  categories_excluded: string[];
  warmup_minutes_excluded: number;
}

export default function SATReport() {
  const [data, setData] = useState<SATReportData | null>(null);
  const [loading, setLoading] = useState(true);
  const [reportType, setReportType] = useState<'current' | 'daily' | 'weekly'>('current');

  useEffect(() => {
    fetchSATReport();
    const interval = setInterval(fetchSATReport, 60000);
    return () => clearInterval(interval);
  }, [reportType]);

  const fetchSATReport = async () => {
    try {
      const response = await fetch(`/api/mes/sat-report?type=${reportType}`);
      const result = await response.json();
      setData(result);
      setLoading(false);
    } catch (error) {
      console.error('Failed to fetch SAT report:', error);
    }
  };

  const downloadReport = () => {
    // Generate PDF report
    window.open(`/api/mes/sat-report/pdf?type=${reportType}`, '_blank');
  };

  if (loading) {
    return (
      <div className="animate-pulse">
        <Card>
          <CardHeader>
            <div className="h-8 bg-gray-200 rounded w-1/3"></div>
          </CardHeader>
          <CardContent>
            <div className="h-64 bg-gray-100 rounded"></div>
          </CardContent>
        </Card>
      </div>
    );
  }

  if (!data) return null;

  const COLORS = ['#ef4444', '#f59e0b', '#eab308', '#84cc16', '#10b981', '#06b6d4'];

  const formatPercentage = (value: number) => `${(value * 100).toFixed(1)}%`;

  return (
    <div className="space-y-6">
      <Card>
        <CardHeader className="flex flex-row items-center justify-between">
          <div>
            <CardTitle className="text-2xl font-bold">SAT Report</CardTitle>
            <p className="text-sm text-gray-600 mt-1">
              {new Date(data.metrics.period_start).toLocaleString()} - 
              {new Date(data.metrics.period_end).toLocaleString()}
            </p>
          </div>
          <div className="flex gap-2">
            <Tabs value={reportType} onValueChange={(v) => setReportType(v as any)}>
              <TabsList>
                <TabsTrigger value="current">Current</TabsTrigger>
                <TabsTrigger value="daily">Daily</TabsTrigger>
                <TabsTrigger value="weekly">Weekly</TabsTrigger>
              </TabsList>
            </Tabs>
            <Button onClick={downloadReport} variant="outline">
              <Download className="w-4 h-4 mr-2" />
              Export PDF
            </Button>
          </div>
        </CardHeader>
        <CardContent>
          {/* SAT Score Summary */}
          <div className="bg-gradient-to-r from-blue-50 to-indigo-50 rounded-lg p-6 mb-6">
            <div className="flex items-center justify-between">
              <div>
                <h3 className="text-lg font-semibold mb-2">SAT Availability Score</h3>
                <div className="flex items-baseline gap-2">
                  <span className="text-4xl font-bold">
                    {formatPercentage(data.metrics.availability)}
                  </span>
                  <span className="text-gray-600">vs</span>
                  <span className="text-2xl text-gray-700">
                    {formatPercentage(data.metrics.threshold)} threshold
                  </span>
                </div>
              </div>
              <div className="text-center">
                {data.metrics.passed ? (
                  <>
                    <CheckCircle className="w-16 h-16 text-green-600 mb-2" />
                    <Badge className="bg-green-100 text-green-800">PASSED</Badge>
                  </>
                ) : (
                  <>
                    <XCircle className="w-16 h-16 text-red-600 mb-2" />
                    <Badge className="bg-red-100 text-red-800">FAILED</Badge>
                  </>
                )}
              </div>
            </div>
            
            <div className="mt-4">
              <Progress 
                value={data.metrics.availability * 100} 
                className="h-3"
              />
              <div 
                className="relative -mt-3"
                style={{ left: `${data.metrics.threshold * 100}%` }}
              >
                <div className="absolute w-0.5 h-5 bg-red-600" />
                <div className="absolute -top-6 -left-10 text-xs text-red-600">
                  Threshold
                </div>
              </div>
            </div>
          </div>

          {/* OEE Metrics */}
          <div className="grid grid-cols-4 gap-4 mb-6">
            <Card>
              <CardContent className="pt-6">
                <div className="flex items-center justify-between">
                  <div>
                    <p className="text-sm text-gray-600">Availability</p>
                    <p className="text-2xl font-bold">
                      {formatPercentage(data.metrics.availability)}
                    </p>
                  </div>
                  <Clock className="w-8 h-8 text-blue-500" />
                </div>
              </CardContent>
            </Card>
            
            <Card>
              <CardContent className="pt-6">
                <div className="flex items-center justify-between">
                  <div>
                    <p className="text-sm text-gray-600">Performance</p>
                    <p className="text-2xl font-bold">
                      {formatPercentage(data.metrics.performance)}
                    </p>
                  </div>
                  <TrendingUp className="w-8 h-8 text-green-500" />
                </div>
              </CardContent>
            </Card>
            
            <Card>
              <CardContent className="pt-6">
                <div className="flex items-center justify-between">
                  <div>
                    <p className="text-sm text-gray-600">Quality</p>
                    <p className="text-2xl font-bold">
                      {formatPercentage(data.metrics.quality)}
                    </p>
                  </div>
                  <CheckCircle className="w-8 h-8 text-purple-500" />
                </div>
              </CardContent>
            </Card>
            
            <Card>
              <CardContent className="pt-6">
                <div className="flex items-center justify-between">
                  <div>
                    <p className="text-sm text-gray-600">OEE</p>
                    <p className="text-2xl font-bold">
                      {formatPercentage(data.metrics.oee)}
                    </p>
                  </div>
                  <AlertCircle className="w-8 h-8 text-orange-500" />
                </div>
              </CardContent>
            </Card>
          </div>

          <Tabs defaultValue="downtime" className="w-full">
            <TabsList className="grid w-full grid-cols-3">
              <TabsTrigger value="downtime">Downtime Analysis</TabsTrigger>
              <TabsTrigger value="rejects">Rejection Analysis</TabsTrigger>
              <TabsTrigger value="trends">Availability Trend</TabsTrigger>
            </TabsList>
            
            <TabsContent value="downtime" className="mt-4">
              <div className="grid grid-cols-2 gap-4">
                <div>
                  <h4 className="text-sm font-semibold mb-2">Downtime by Category</h4>
                  <ResponsiveContainer width="100%" height={300}>
                    <PieChart>
                      <Pie
                        data={data.downtime_breakdown}
                        dataKey="duration_minutes"
                        nameKey="category"
                        cx="50%"
                        cy="50%"
                        outerRadius={100}
                        label={({category, impact_pct}) => 
                          `${category}: ${(impact_pct * 100).toFixed(1)}%`
                        }
                      >
                        {data.downtime_breakdown.map((entry, index) => (
                          <Cell key={index} fill={COLORS[index % COLORS.length]} />
                        ))}
                      </Pie>
                      <Tooltip />
                    </PieChart>
                  </ResponsiveContainer>
                </div>
                
                <div>
                  <h4 className="text-sm font-semibold mb-2">Downtime Details</h4>
                  <Table>
                    <TableHeader>
                      <TableRow>
                        <TableHead>Category</TableHead>
                        <TableHead>Count</TableHead>
                        <TableHead>Duration (min)</TableHead>
                        <TableHead>Impact</TableHead>
                      </TableRow>
                    </TableHeader>
                    <TableBody>
                      {data.downtime_breakdown.map((item, idx) => (
                        <TableRow key={idx}>
                          <TableCell className="font-medium">{item.category}</TableCell>
                          <TableCell>{item.count}</TableCell>
                          <TableCell>{item.duration_minutes.toFixed(1)}</TableCell>
                          <TableCell>
                            <Badge variant="outline">
                              {(item.impact_pct * 100).toFixed(1)}%
                            </Badge>
                          </TableCell>
                        </TableRow>
                      ))}
                    </TableBody>
                  </Table>
                </div>
              </div>
            </TabsContent>
            
            <TabsContent value="rejects" className="mt-4">
              <ResponsiveContainer width="100%" height={300}>
                <BarChart data={data.rejection_breakdown}>
                  <CartesianGrid strokeDasharray="3 3" />
                  <XAxis dataKey="reason" angle={-45} textAnchor="end" height={100} />
                  <YAxis />
                  <Tooltip />
                  <Legend />
                  <Bar dataKey="count" fill="#ef4444" name="Reject Count" />
                </BarChart>
              </ResponsiveContainer>
            </TabsContent>
            
            <TabsContent value="trends" className="mt-4">
              <ResponsiveContainer width="100%" height={300}>
                <BarChart data={data.hourly_availability}>
                  <CartesianGrid strokeDasharray="3 3" />
                  <XAxis dataKey="hour" />
                  <YAxis domain={[0, 1]} tickFormatter={(v) => `${(v * 100).toFixed(0)}%`} />
                  <Tooltip formatter={(v: number) => `${(v * 100).toFixed(1)}%`} />
                  <Legend />
                  <Bar dataKey="availability" fill="#3b82f6" name="Availability" />
                </BarChart>
              </ResponsiveContainer>
            </TabsContent>
          </Tabs>

          {/* Exclusion Info */}
          <div className="mt-6 p-4 bg-gray-50 rounded-lg">
            <h4 className="text-sm font-semibold mb-2">SAT Calculation Parameters</h4>
            <div className="grid grid-cols-3 gap-4 text-sm">
              <div>
                <span className="text-gray-600">Warmup Excluded:</span>
                <span className="ml-2 font-medium">{data.warmup_minutes_excluded} minutes</span>
              </div>
              <div>
                <span className="text-gray-600">Categories Excluded:</span>
                <span className="ml-2 font-medium">{data.categories_excluded.join(', ')}</span>
              </div>
              <div>
                <span className="text-gray-600">Categories Included:</span>
                <span className="ml-2 font-medium">{data.categories_included.join(', ')}</span>
              </div>
            </div>
          </div>
        </CardContent>
      </Card>
    </div>
  );
}