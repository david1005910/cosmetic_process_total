"""
Prediction models for V-STAR MES Platform
P1: Dispense Drift
P2: Cap Feeder Jam  
P3: Wettability Risk
P4: Tact Anomaly
"""

import numpy as np
import pandas as pd
from typing import Dict, List, Any, Optional
import logging
from datetime import datetime, timedelta

logger = logging.getLogger(__name__)


class DispenseDriftPredictor:
    """P1: Detect dispense volume drift across channels"""
    
    def __init__(self):
        self.ewma_alpha = 0.3
        self.drift_threshold = 0.002  # mL/min
        self.model = None  # LightGBM model when trained
    
    async def predict(self, features: np.ndarray, conn) -> Dict[str, Any]:
        """Predict dispense drift using EWMA fallback or trained model"""
        
        # Get recent dispense measurements
        recent_data = await conn.fetch("""
            SELECT channel, pump_ml, measured_at
            FROM dispense_measurement
            WHERE measured_at > NOW() - INTERVAL '2 hours'
            ORDER BY measured_at DESC
        """)
        
        if not recent_data:
            return self._empty_prediction()
        
        # Group by channel and detect drift
        channel_risks = {}
        drivers = []
        
        for channel in range(1, 6):
            channel_data = [r for r in recent_data if r['channel'] == channel]
            if len(channel_data) < 10:
                continue
            
            volumes = [float(r['pump_ml']) for r in channel_data]
            drift = self._calculate_drift_ewma(volumes)
            
            if abs(drift) > self.drift_threshold:
                channel_risks[channel] = abs(drift)
                drivers.append(f"Channel {channel} drift: {drift:.4f} mL/min")
        
        # Calculate overall risk
        if channel_risks:
            max_risk_channel = max(channel_risks, key=channel_risks.get)
            risk_score = min(1.0, channel_risks[max_risk_channel] / 0.01)  # Normalize
            
            recommendation = f"Calibrate channel {max_risk_channel} pump. Check for wear or blockage."
            
            # Add temperature correlation if available
            temp_data = await conn.fetchval("""
                SELECT AVG(value) FROM tag_sample
                WHERE tag_name = 'ST05.SolutionTemp'
                AND time > NOW() - INTERVAL '1 hour'
            """)
            
            if temp_data and temp_data > 25:
                drivers.append(f"Solution temperature elevated: {temp_data:.1f}°C")
                recommendation += " Check solution temperature control."
        else:
            risk_score = 0.0
            recommendation = "All channels within tolerance"
        
        return {
            'confidence': 0.7 if self.model is None else 0.9,
            'risk_score': risk_score,
            'drivers': drivers[:3],  # Top 3 drivers
            'recommendation': recommendation
        }
    
    def _calculate_drift_ewma(self, values: List[float]) -> float:
        """Calculate drift using EWMA"""
        if len(values) < 2:
            return 0.0
        
        ewma = values[0]
        ewma_values = [ewma]
        
        for v in values[1:]:
            ewma = self.ewma_alpha * v + (1 - self.ewma_alpha) * ewma
            ewma_values.append(ewma)
        
        # Simple linear regression on EWMA values
        n = len(ewma_values)
        x = np.arange(n)
        y = np.array(ewma_values)
        
        slope = (n * np.sum(x * y) - np.sum(x) * np.sum(y)) / (n * np.sum(x**2) - np.sum(x)**2)
        
        return slope
    
    def _empty_prediction(self) -> Dict[str, Any]:
        return {
            'confidence': 0.0,
            'risk_score': 0.0,
            'drivers': ['Insufficient data'],
            'recommendation': 'Waiting for more measurements'
        }
    
    def get_default_drivers(self) -> List[str]:
        return ['Normal operation']
    
    def get_default_recommendation(self) -> str:
        return 'Continue monitoring'


class CapFeederJamPredictor:
    """P2: Predict cap feeder jam using degradation model"""
    
    def __init__(self):
        self.degradation_threshold = 0.85  # 85% feed rate
        self.jam_threshold = 0.70  # 70% feed rate indicates imminent jam
    
    async def predict(self, features: np.ndarray, conn) -> Dict[str, Any]:
        """Predict cap feeder jam risk"""
        
        # Get feeder metrics
        feeder_data = await conn.fetch("""
            SELECT 
                feeder_index,
                AVG(feed_rate_pct) as avg_rate,
                MIN(feed_rate_pct) as min_rate,
                STDDEV(feed_rate_pct) as std_rate
            FROM cap_feeding
            WHERE time > NOW() - INTERVAL '30 minutes'
            GROUP BY feeder_index
        """)
        
        if not feeder_data:
            return self._empty_prediction()
        
        drivers = []
        max_risk = 0.0
        critical_feeder = None
        
        for feeder in feeder_data:
            avg_rate = float(feeder['avg_rate']) / 100
            min_rate = float(feeder['min_rate']) / 100
            std_rate = float(feeder['std_rate'] or 0) / 100
            
            # Calculate degradation score
            if avg_rate < self.degradation_threshold:
                risk = 1.0 - (avg_rate / self.degradation_threshold)
                
                if risk > max_risk:
                    max_risk = risk
                    critical_feeder = feeder['feeder_index']
                
                drivers.append(f"Feeder {feeder['feeder_index']}: {avg_rate:.1%} feed rate")
                
                # Check for high variability (sign of impending jam)
                if std_rate > 0.1:
                    drivers.append(f"Feeder {feeder['feeder_index']}: High variability")
                    max_risk = min(1.0, max_risk * 1.2)
        
        # Time to jam estimation (simplified)
        if max_risk > 0:
            if max_risk > 0.5:
                time_to_jam = "< 10 minutes"
                recommendation = f"URGENT: Clean feeder {critical_feeder} immediately"
            elif max_risk > 0.3:
                time_to_jam = "10-30 minutes"
                recommendation = f"Schedule feeder {critical_feeder} cleaning within 30 minutes"
            else:
                time_to_jam = "> 30 minutes"
                recommendation = f"Monitor feeder {critical_feeder} closely"
            
            drivers.append(f"Estimated time to jam: {time_to_jam}")
        else:
            recommendation = "All feeders operating normally"
        
        return {
            'confidence': 0.8,
            'risk_score': max_risk,
            'drivers': drivers[:3],
            'recommendation': recommendation
        }
    
    def _empty_prediction(self) -> Dict[str, Any]:
        return {
            'confidence': 0.0,
            'risk_score': 0.0,
            'drivers': ['No feeder data available'],
            'recommendation': 'Check feeder sensors'
        }
    
    def get_default_drivers(self) -> List[str]:
        return ['Feeder monitoring active']
    
    def get_default_recommendation(self) -> str:
        return 'Maintain regular cleaning schedule'


class WettabilityPredictor:
    """P3: Predict wettability issues based on plasma-to-dispense time"""
    
    def __init__(self):
        self.critical_time_ms = 180000  # 3 minutes
        self.theta_threshold = 50.0  # degrees
    
    async def predict(self, features: np.ndarray, conn) -> Dict[str, Any]:
        """Predict wettability risk"""
        
        # Get recent wettability measurements
        wettability_data = await conn.fetch("""
            SELECT 
                plasma_to_dispense_ms,
                wettability_angle_deg,
                wettability_risk_flag,
                unit_id
            FROM dispense_measurement
            WHERE measured_at > NOW() - INTERVAL '1 hour'
            AND plasma_to_dispense_ms IS NOT NULL
            ORDER BY measured_at DESC
            LIMIT 100
        """)
        
        if not wettability_data:
            return self._empty_prediction()
        
        drivers = []
        risk_units = []
        
        # Analyze wettability risks
        high_risk_count = 0
        total_count = len(wettability_data)
        max_time = 0
        
        for record in wettability_data:
            time_ms = record['plasma_to_dispense_ms']
            angle = record['wettability_angle_deg']
            risk_flag = record['wettability_risk_flag']
            
            if time_ms > max_time:
                max_time = time_ms
            
            if risk_flag or (angle and angle > self.theta_threshold):
                high_risk_count += 1
                risk_units.append(record['unit_id'])
                
                if time_ms > self.critical_time_ms:
                    drivers.append(f"Unit {record['unit_id']}: {time_ms/1000:.1f}s delay")
        
        # Check for buffer congestion pattern
        buffer_congestion = await conn.fetchval("""
            SELECT COUNT(*) FROM production_event
            WHERE event_type = 'MICRO_STOP'
            AND station IN ('ST04', 'ST05')
            AND started_at > NOW() - INTERVAL '1 hour'
        """)
        
        if buffer_congestion and buffer_congestion > 3:
            drivers.append(f"Buffer congestion detected: {buffer_congestion} micro-stops")
        
        # Calculate risk score
        risk_score = high_risk_count / total_count if total_count > 0 else 0
        
        if max_time > self.critical_time_ms:
            drivers.insert(0, f"Max delay: {max_time/1000:.1f}s (critical: {self.critical_time_ms/1000}s)")
            risk_score = min(1.0, risk_score * 1.5)
        
        # Recommendation
        if risk_score > 0.3:
            recommendation = "Clear buffer between ST04-ST05. Consider purging high-risk units on restart."
        elif risk_score > 0.1:
            recommendation = "Monitor buffer times. Prepare for potential purge on next stop."
        else:
            recommendation = "Wettability within acceptable range"
        
        return {
            'confidence': 0.85,
            'risk_score': risk_score,
            'drivers': drivers[:3],
            'recommendation': recommendation,
            'affected_units': len(risk_units)
        }
    
    def _empty_prediction(self) -> Dict[str, Any]:
        return {
            'confidence': 0.0,
            'risk_score': 0.0,
            'drivers': ['No wettability data'],
            'recommendation': 'Check plasma and dispense timestamps'
        }
    
    async def calibrate(self, theta_infinity: float, tau: float, dose_params: Dict):
        """Update wettability model parameters"""
        # Store calibration in config or database
        pass
    
    def get_default_drivers(self) -> List[str]:
        return ['Wettability monitoring active']
    
    def get_default_recommendation(self) -> str:
        return 'Maintain buffer flow'


class TactAnomalyPredictor:
    """P4: Detect tact time anomalies and bottlenecks"""
    
    def __init__(self):
        self.target_tact_ms = 5400  # 5.4 seconds
        self.tolerance_pct = 0.1  # 10% tolerance
    
    async def predict(self, features: np.ndarray, conn) -> Dict[str, Any]:
        """Predict tact time anomalies and identify bottlenecks"""
        
        # Get recent tact times
        tact_data = await conn.fetch("""
            SELECT 
                started_at,
                completed_at,
                state,
                EXTRACT(EPOCH FROM (completed_at - started_at)) * 1000 as cycle_time_ms
            FROM cartridge_unit
            WHERE completed_at IS NOT NULL
            AND started_at > NOW() - INTERVAL '1 hour'
            ORDER BY started_at DESC
            LIMIT 100
        """)
        
        if not tact_data:
            return self._empty_prediction()
        
        drivers = []
        
        # Calculate tact statistics
        tact_times = [float(r['cycle_time_ms']) for r in tact_data if r['cycle_time_ms']]
        
        if not tact_times:
            return self._empty_prediction()
        
        avg_tact = np.mean(tact_times)
        std_tact = np.std(tact_times)
        max_tact = max(tact_times)
        min_tact = min(tact_times)
        
        # Detect anomalies
        anomaly_count = sum(1 for t in tact_times 
                           if abs(t - self.target_tact_ms) > self.target_tact_ms * self.tolerance_pct)
        
        anomaly_rate = anomaly_count / len(tact_times)
        
        # Find bottleneck station
        station_times = await conn.fetch("""
            SELECT 
                tag_name,
                AVG(value) as avg_time
            FROM tag_sample
            WHERE tag_name LIKE 'ST%.ProcessTime'
            AND time > NOW() - INTERVAL '1 hour'
            GROUP BY tag_name
            ORDER BY avg_time DESC
            LIMIT 1
        """)
        
        bottleneck_station = None
        if station_times:
            bottleneck_station = station_times[0]['tag_name'].split('.')[0]
            drivers.append(f"Bottleneck: {bottleneck_station}")
        
        # Calculate achievable production
        available_time_hr = 3600  # 1 hour in seconds
        current_rate = available_time_hr / (avg_tact / 1000) if avg_tact > 0 else 0
        target_rate = available_time_hr / (self.target_tact_ms / 1000)
        
        efficiency = current_rate / target_rate if target_rate > 0 else 0
        
        drivers.append(f"Current: {current_rate:.0f} units/hr (target: {target_rate:.0f})")
        drivers.append(f"Tact: {avg_tact/1000:.2f}s ± {std_tact/1000:.2f}s")
        
        # Risk score based on deviation from target
        risk_score = min(1.0, abs(avg_tact - self.target_tact_ms) / self.target_tact_ms)
        
        # Recommendation
        if efficiency < 0.85:
            recommendation = f"Line efficiency {efficiency:.1%}. "
            if bottleneck_station:
                recommendation += f"Focus on {bottleneck_station} optimization."
            else:
                recommendation += "Review overall line balance."
        elif anomaly_rate > 0.2:
            recommendation = f"High variability ({anomaly_rate:.1%} anomalies). Check for intermittent issues."
        else:
            recommendation = f"Line performing at {efficiency:.1%} efficiency"
        
        return {
            'confidence': 0.9,
            'risk_score': risk_score,
            'drivers': drivers[:3],
            'recommendation': recommendation,
            'metrics': {
                'avg_tact_ms': avg_tact,
                'efficiency': efficiency,
                'anomaly_rate': anomaly_rate
            }
        }
    
    def _empty_prediction(self) -> Dict[str, Any]:
        return {
            'confidence': 0.0,
            'risk_score': 0.0,
            'drivers': ['Insufficient production data'],
            'recommendation': 'Waiting for production cycles'
        }
    
    def get_default_drivers(self) -> List[str]:
        return ['Tact monitoring active']
    
    def get_default_recommendation(self) -> str:
        return 'Monitor line performance'