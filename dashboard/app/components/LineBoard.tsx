'use client';

import { useState, useEffect } from 'react';
import { format } from 'date-fns';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import axios from 'axios';

// Types
interface StationData {
  id: string;
  name: string;
  status: 'idle' | 'active' | 'error';
  currentUnit: string | null;
  cycleTime: number;
}

interface DiagnosisCard {
  type: string;
  confidence: number;
  risk_score: number;
  drivers: string[];
  recommendation: string;
  metrics?: any;
}

const API_BASE = process.env.NEXT_PUBLIC_API_BASE || 'http://localhost:8080';
const PREDICTION_API = process.env.NEXT_PUBLIC_PREDICTION_API || 'http://localhost:8000';

export default function LineBoard() {
  const queryClient = useQueryClient();
  const [selectedUnit, setSelectedUnit] = useState<string | null>(null);
  const [sseConnection, setSseConnection] = useState<EventSource | null>(null);
  
  // Initial station states
  const [stations, setStations] = useState<StationData[]>([
    { id: 'ST01', name: 'Loading', status: 'active', currentUnit: 'C2024-0001', cycleTime: 0 },
    { id: 'ST02', name: 'Insert', status: 'idle', currentUnit: null, cycleTime: 0 },
    { id: 'ST03', name: 'Cap Supply', status: 'idle', currentUnit: null, cycleTime: 0 },
    { id: 'ST04', name: 'Plasma', status: 'idle', currentUnit: null, cycleTime: 0 },
    { id: 'ST05', name: 'Dispense', status: 'idle', currentUnit: null, cycleTime: 0 },
    { id: 'ST06', name: 'Capping', status: 'idle', currentUnit: null, cycleTime: 0 },
    { id: 'ST07', name: 'Inspection', status: 'idle', currentUnit: null, cycleTime: 0 },
  ]);
  
  // Fetch current production status
  const { data: productionStatus } = useQuery({
    queryKey: ['production-status'],
    queryFn: async () => {
      const response = await axios.get(`${API_BASE}/api/v1/production/current`);
      return response.data;
    },
    refetchInterval: 5000
  });
  
  // Fetch diagnosis data
  const { data: diagnosis, isLoading: diagnosisLoading } = useQuery({
    queryKey: ['diagnosis'],
    queryFn: async () => {
      const response = await axios.get(`${PREDICTION_API}/diagnosis/current`);
      return response.data;
    },
    refetchInterval: 30000
  });

  // Setup SSE connection for real-time updates
  useEffect(() => {
    const eventSource = new EventSource(`${API_BASE}/api/v1/events/stream`);
    
    eventSource.onmessage = (event) => {
      const data = JSON.parse(event.data);
      handleRealtimeUpdate(data);
    };
    
    eventSource.onerror = (error) => {
      console.error('SSE connection error:', error);
      eventSource.close();
      // Reconnect after 5 seconds
      setTimeout(() => {
        setSseConnection(new EventSource(`${API_BASE}/api/v1/events/stream`));
      }, 5000);
    };
    
    setSseConnection(eventSource);
    
    return () => {
      eventSource.close();
    };
  }, []);
  
  const handleRealtimeUpdate = (data: any) => {
    if (data.type === 'unit_update') {
      updateStationStatus(data.station, data.unit_id, data.status);
    } else if (data.type === 'alarm') {
      handleAlarm(data);
    }
  };
  
  const updateStationStatus = (stationId: string, unitId: string, status: string) => {
    setStations(prev => prev.map(station => {
      if (station.id === stationId) {
        return {
          ...station,
          currentUnit: unitId,
          status: status === 'FAILED' ? 'error' : 
                  status === 'PROCESSING' ? 'active' : 'idle',
          cycleTime: status === 'COMPLETED' ? station.cycleTime : 0
        };
      }
      return station;
    }));
  };
  
  const handleAlarm = (alarm: any) => {
    // Show alarm notification
    console.log('Alarm received:', alarm);
  };
  
  // Calculate line efficiency
  const calculateEfficiency = () => {
    if (!productionStatus) return 0;
    const { unitsProduced, targetUnits } = productionStatus;
    return (unitsProduced / targetUnits) * 100;
  };
  
  // Get risk level color
  const getRiskColor = (riskScore: number) => {
    if (riskScore > 0.7) return 'text-red-500';
    if (riskScore > 0.4) return 'text-yellow-500';
    return 'text-green-500';
  };
  
  // Simulate station updates (for demo)
  useEffect(() => {
    if (!productionStatus) return;
    
    const interval = setInterval(() => {
      // Update cycle times based on production data
      setStations(prev => prev.map(station => ({
        ...station,
        cycleTime: station.status === 'active' 
          ? productionStatus.avgCycleTime || Math.random() * 2 + 4 
          : station.cycleTime
      })));
    }, 2000);

    return () => clearInterval(interval);
  }, [productionStatus]);

  return (
    <div className="min-h-screen bg-gray-900 text-white p-6">
      {/* Header */}
      <header className="mb-8">
        <h1 className="text-4xl font-bold">V-STAR Line Monitoring</h1>
        <div className="flex gap-4 mt-4">
          <div className="bg-gray-800 rounded-lg p-3">
            <span className="text-gray-400">Line Efficiency</span>
            <span className="text-2xl font-bold ml-2">
              {calculateEfficiency().toFixed(1)}%
            </span>
          </div>
          <div className="bg-gray-800 rounded-lg p-3">
            <span className="text-gray-400">Production</span>
            <span className="text-2xl font-bold ml-2">
              {productionStatus?.unitsProduced || 0} / {productionStatus?.targetUnits || 600}
            </span>
          </div>
          <div className="bg-gray-800 rounded-lg p-3">
            <span className="text-gray-400">Tact Time</span>
            <span className="text-2xl font-bold ml-2">
              {productionStatus?.currentTactTime?.toFixed(1) || '5.4'}s
            </span>
          </div>
        </div>
      </header>
      
      {/* Station Pipeline */}
      <div className="grid grid-cols-7 gap-4 mb-8">
        {stations.map((station) => (
          <div
            key={station.id}
            className={`
              bg-gray-800 rounded-lg p-4 border-2 transition-all
              ${station.status === 'active' ? 'border-green-500' : ''}
              ${station.status === 'error' ? 'border-red-500' : ''}
              ${station.status === 'idle' ? 'border-gray-600' : ''}
            `}
          >
            <div className="text-lg font-semibold">{station.name}</div>
            <div className="text-sm text-gray-400 mt-1">
              Unit: {station.currentUnit || '-'}
            </div>
            <div className="mt-2 text-xs">
              {station.cycleTime > 0 && (
                <span className={station.cycleTime > 5.4 ? 'text-yellow-400' : ''}>
                  {station.cycleTime.toFixed(1)}s
                </span>
              )}
            </div>
          </div>
        ))}
      </div>
      
      {/* Diagnosis Cards */}
      <div className="grid grid-cols-4 gap-4">
        {/* P1: Dispense Drift */}
        <Card className="bg-gray-800 border-gray-700">
          <CardHeader>
            <CardTitle className="text-white">P1: Dispense Drift</CardTitle>
          </CardHeader>
          <CardContent>
            {diagnosis?.predictions?.find(p => p.type === 'P1') ? (
              <>
                <div className={`text-2xl font-bold ${getRiskColor(diagnosis.predictions.find(p => p.type === 'P1').risk_score)}`}>
                  Risk: {(diagnosis.predictions.find(p => p.type === 'P1').risk_score * 100).toFixed(0)}%
                </div>
                <div className="text-sm text-gray-400 mt-2">
                  {diagnosis.predictions.find(p => p.type === 'P1').drivers[0]}
                </div>
                <div className="text-xs text-gray-500 mt-1">
                  {diagnosis.predictions.find(p => p.type === 'P1').recommendation}
                </div>
              </>
            ) : (
              <div className="text-2xl font-bold text-green-500">
                Normal
              </div>
            )}
          </CardContent>
        </Card>

        {/* P2: Cap Jam */}
        <Card className="bg-gray-800 border-gray-700">
          <CardHeader>
            <CardTitle className="text-white">P2: Cap Feeder Jam</CardTitle>
          </CardHeader>
          <CardContent>
            {diagnosis?.predictions?.find(p => p.type === 'P2') ? (
              <>
                <div className={`text-2xl font-bold ${getRiskColor(diagnosis.predictions.find(p => p.type === 'P2').risk_score)}`}>
                  Risk: {(diagnosis.predictions.find(p => p.type === 'P2').risk_score * 100).toFixed(0)}%
                </div>
                <div className="text-sm text-gray-400 mt-2">
                  {diagnosis.predictions.find(p => p.type === 'P2').drivers[0]}
                </div>
                <div className="text-xs text-gray-500 mt-1">
                  {diagnosis.predictions.find(p => p.type === 'P2').recommendation}
                </div>
              </>
            ) : (
              <div className="text-2xl font-bold text-yellow-500">
                Monitoring
              </div>
            )}
          </CardContent>
        </Card>

        {/* P3: Wettability */}
        <Card className="bg-gray-800 border-gray-700">
          <CardHeader>
            <CardTitle className="text-white">P3: Wettability</CardTitle>
          </CardHeader>
          <CardContent>
            {diagnosis?.predictions?.find(p => p.type === 'P3') ? (
              <>
                <div className={`text-2xl font-bold ${getRiskColor(diagnosis.predictions.find(p => p.type === 'P3').risk_score)}`}>
                  Risk: {(diagnosis.predictions.find(p => p.type === 'P3').risk_score * 100).toFixed(0)}%
                </div>
                <div className="text-sm text-gray-400 mt-2">
                  {diagnosis.predictions.find(p => p.type === 'P3').drivers[0]}
                </div>
                <div className="text-xs text-gray-500 mt-1">
                  {diagnosis.predictions.find(p => p.type === 'P3').recommendation}
                </div>
              </>
            ) : (
              <div className="text-2xl font-bold text-green-500">
                Good
              </div>
            )}
          </CardContent>
        </Card>

        {/* P4: Tact Anomaly */}
        <Card className="bg-gray-800 border-gray-700">
          <CardHeader>
            <CardTitle className="text-white">P4: Tact Anomaly</CardTitle>
          </CardHeader>
          <CardContent>
            {diagnosis?.predictions?.find(p => p.type === 'P4') ? (
              <>
                <div className={`text-2xl font-bold ${getRiskColor(diagnosis.predictions.find(p => p.type === 'P4').risk_score)}`}>
                  {(diagnosis.predictions.find(p => p.type === 'P4').metrics?.efficiency * 100).toFixed(0)}% Eff.
                </div>
                <div className="text-sm text-gray-400 mt-2">
                  {diagnosis.predictions.find(p => p.type === 'P4').drivers[0]}
                </div>
                <div className="text-xs text-gray-500 mt-1">
                  {diagnosis.predictions.find(p => p.type === 'P4').recommendation}
                </div>
              </>
            ) : (
              <div className="text-2xl font-bold text-green-500">
                Normal
              </div>
            )}
          </CardContent>
        </Card>
      </div>
      
      {/* RAG Insights */}
      {diagnosis?.narrative && (
        <div className="mt-6 bg-gray-800 rounded-lg p-4">
          <h3 className="text-lg font-semibold mb-2">Analysis Summary</h3>
          <p className="text-gray-300">{diagnosis.narrative}</p>
          <div className="mt-2 text-sm text-gray-400">
            Confidence: {diagnosis.confidence_level} | 
            Based on {diagnosis.historical_matches?.length || 0} similar cases
          </div>
        </div>
      )}
    </div>
  );
}

// Additional helper components
function Card({ className, children }: { className?: string; children: React.ReactNode }) {
  return (
    <div className={`rounded-lg shadow-lg ${className}`}>
      {children}
    </div>
  );
}

function CardHeader({ children }: { children: React.ReactNode }) {
  return <div className="p-4 border-b border-gray-700">{children}</div>;
}

function CardTitle({ className, children }: { className?: string; children: React.ReactNode }) {
  return <h3 className={`text-lg font-semibold ${className}`}>{children}</h3>;
}

function CardContent({ children }: { children: React.ReactNode }) {
  return <div className="p-4">{children}</div>;
}