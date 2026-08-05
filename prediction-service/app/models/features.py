"""
Feature extraction for prediction models
Converts raw measurements to 64-dimensional feature vectors
"""

import numpy as np
import pandas as pd
from typing import List, Dict, Optional, Tuple
from datetime import datetime, timedelta
import logging

logger = logging.getLogger(__name__)

# Feature order is CRITICAL - do not change without reindexing
FEATURE_NAMES = [
    # Production metrics (10)
    'units_per_hour', 'avg_tact_time', 'tact_std', 'efficiency_pct',
    'quality_rate', 'availability_rate', 'oee_score', 'units_in_buffer',
    'line_speed_ratio', 'cumulative_units',
    
    # Station ST02 - Insert (6)
    'st02_avg_force', 'st02_max_force', 'st02_force_std', 
    'st02_anomaly_score', 'st02_curve_peaks', 'st02_success_rate',
    
    # Station ST03 - Cap feeding (6)
    'st03_feeder1_rate', 'st03_feeder2_rate', 'st03_feeder3_rate',
    'st03_min_feed_rate', 'st03_feed_variability', 'st03_jam_risk',
    
    # Station ST04 - Plasma (8)
    'st04_avg_power', 'st04_power_std', 'st04_avg_duration', 
    'st04_duration_std', 'st04_avg_dose', 'st04_dose_std',
    'st04_treatment_rate', 'st04_exit_delay',
    
    # Station ST05 - Dispense (15)
    'st05_ch1_pump_avg', 'st05_ch2_pump_avg', 'st05_ch3_pump_avg',
    'st05_ch4_pump_avg', 'st05_ch5_pump_avg', 'st05_pump_total_avg',
    'st05_pump_std', 'st05_pump_drift', 'st05_vision_gap_avg',
    'st05_vision_gap_max', 'st05_temp_avg', 'st05_temp_trend',
    'st05_entry_delay', 'st05_channel_variance', 'st05_out_of_spec_rate',
    
    # Wettability metrics (6)
    'wettability_avg_angle', 'wettability_max_angle', 'wettability_risk_rate',
    'plasma_to_dispense_avg', 'plasma_to_dispense_max', 'buffer_time_ratio',
    
    # Station ST06 - Capping (4)
    'st06_avg_torque', 'st06_torque_std', 'st06_success_rate', 'st06_reject_rate',
    
    # Station ST07 - Inspection (4)
    'st07_vision_pass_rate', 'st07_reject_v01', 'st07_reject_v02', 'st07_reject_c01',
    
    # Environmental (5)
    'hour_of_day', 'day_of_week', 'shift_id', 'operator_changes', 'ambient_conditions'
]

assert len(FEATURE_NAMES) == 64, f"Expected 64 features, got {len(FEATURE_NAMES)}"


class FeatureExtractor:
    """Extract features from raw measurements for prediction models"""
    
    def __init__(self, window_minutes: int = 30):
        self.window_minutes = window_minutes
        self.feature_stats = self._load_normalization_stats()
    
    def _load_normalization_stats(self) -> Dict[str, Tuple[float, float]]:
        """Load mean and std for each feature for normalization"""
        # In production, load from database or file
        # For now, use reasonable defaults
        stats = {}
        for feature in FEATURE_NAMES:
            if 'rate' in feature or 'pct' in feature:
                stats[feature] = (0.9, 0.1)  # Rates around 90%
            elif 'avg' in feature or 'mean' in feature:
                stats[feature] = (10.0, 2.0)  # Averages
            elif 'std' in feature:
                stats[feature] = (1.0, 0.5)  # Standard deviations
            else:
                stats[feature] = (0.0, 1.0)  # Default normalization
        return stats
    
    async def extract_current_window(self, conn) -> Optional[np.ndarray]:
        """Extract features for current time window"""
        end_time = datetime.utcnow()
        start_time = end_time - timedelta(minutes=self.window_minutes)
        
        features = await self.extract_window(conn, start_time, end_time)
        return features
    
    async def extract_window(self, conn, start_time: datetime, end_time: datetime) -> Optional[np.ndarray]:
        """Extract 64-dimensional feature vector for given time window"""
        
        try:
            feature_dict = {}
            
            # Production metrics
            prod_features = await self._extract_production_features(conn, start_time, end_time)
            feature_dict.update(prod_features)
            
            # Station-specific features
            st02_features = await self._extract_st02_features(conn, start_time, end_time)
            feature_dict.update(st02_features)
            
            st03_features = await self._extract_st03_features(conn, start_time, end_time)
            feature_dict.update(st03_features)
            
            st04_features = await self._extract_st04_features(conn, start_time, end_time)
            feature_dict.update(st04_features)
            
            st05_features = await self._extract_st05_features(conn, start_time, end_time)
            feature_dict.update(st05_features)
            
            wettability_features = await self._extract_wettability_features(conn, start_time, end_time)
            feature_dict.update(wettability_features)
            
            st06_features = await self._extract_st06_features(conn, start_time, end_time)
            feature_dict.update(st06_features)
            
            st07_features = await self._extract_st07_features(conn, start_time, end_time)
            feature_dict.update(st07_features)
            
            env_features = self._extract_environmental_features(start_time, end_time)
            feature_dict.update(env_features)
            
            # Create feature vector in correct order
            feature_vector = np.zeros(64)
            for i, feature_name in enumerate(FEATURE_NAMES):
                if feature_name in feature_dict:
                    feature_vector[i] = feature_dict[feature_name]
                else:
                    logger.warning(f"Missing feature: {feature_name}")
            
            # Normalize features
            normalized_vector = self._normalize_features(feature_vector)
            
            return normalized_vector
            
        except Exception as e:
            logger.error(f"Failed to extract features: {e}")
            return None
    
    async def _extract_production_features(self, conn, start_time, end_time) -> Dict[str, float]:
        """Extract production-related features"""
        features = {}
        
        # Query production data
        result = await conn.fetchrow("""
            SELECT 
                COUNT(*) as unit_count,
                AVG(EXTRACT(EPOCH FROM (completed_at - started_at))) as avg_cycle_seconds,
                STDDEV(EXTRACT(EPOCH FROM (completed_at - started_at))) as std_cycle_seconds,
                COUNT(*) FILTER (WHERE quality_status = 'PASSED') as passed_units
            FROM cartridge_unit
            WHERE started_at BETWEEN $1 AND $2
            AND completed_at IS NOT NULL
        """, start_time, end_time)
        
        if result:
            duration_hours = (end_time - start_time).total_seconds() / 3600
            units = result['unit_count'] or 0
            
            features['units_per_hour'] = units / duration_hours if duration_hours > 0 else 0
            features['avg_tact_time'] = result['avg_cycle_seconds'] or 5.4
            features['tact_std'] = result['std_cycle_seconds'] or 0.5
            features['quality_rate'] = (result['passed_units'] / units) if units > 0 else 0
            
            # Calculate efficiency
            target_tact = 5.4  # seconds
            actual_tact = features['avg_tact_time']
            features['efficiency_pct'] = min(1.0, target_tact / actual_tact) if actual_tact > 0 else 0
            
            # Placeholder for other metrics
            features['availability_rate'] = 0.9  # Would calculate from downtime events
            features['oee_score'] = features['efficiency_pct'] * features['quality_rate'] * features['availability_rate']
            features['units_in_buffer'] = 0  # Would calculate from station states
            features['line_speed_ratio'] = features['efficiency_pct']
            features['cumulative_units'] = units
        
        return features
    
    async def _extract_st05_features(self, conn, start_time, end_time) -> Dict[str, float]:
        """Extract ST05 dispense features"""
        features = {}
        
        # Query dispense data
        result = await conn.fetch("""
            SELECT 
                channel,
                AVG(pump_ml) as avg_pump,
                STDDEV(pump_ml) as std_pump,
                AVG(pump_ml - vision_ml) as avg_gap,
                MAX(ABS(pump_ml - vision_ml)) as max_gap,
                COUNT(*) FILTER (WHERE ABS(pump_ml - 10.0) > 0.5) as out_of_spec
            FROM dispense_measurement
            WHERE measured_at BETWEEN $1 AND $2
            GROUP BY channel
        """, start_time, end_time)
        
        # Process by channel
        channel_avgs = []
        for row in result:
            channel = row['channel']
            if 1 <= channel <= 5:
                features[f'st05_ch{channel}_pump_avg'] = row['avg_pump'] or 10.0
                channel_avgs.append(row['avg_pump'] or 10.0)
        
        # Fill missing channels
        for ch in range(1, 6):
            if f'st05_ch{ch}_pump_avg' not in features:
                features[f'st05_ch{ch}_pump_avg'] = 10.0
                channel_avgs.append(10.0)
        
        # Aggregate features
        features['st05_pump_total_avg'] = np.mean(channel_avgs)
        features['st05_pump_std'] = np.std(channel_avgs)
        features['st05_channel_variance'] = np.var(channel_avgs)
        
        # Vision gap features
        if result:
            features['st05_vision_gap_avg'] = np.mean([r['avg_gap'] or 0 for r in result])
            features['st05_vision_gap_max'] = max([r['max_gap'] or 0 for r in result])
            total_measurements = sum([r['count'] for r in result])
            total_out_of_spec = sum([r['out_of_spec'] for r in result])
            features['st05_out_of_spec_rate'] = total_out_of_spec / total_measurements if total_measurements > 0 else 0
        else:
            features['st05_vision_gap_avg'] = 0
            features['st05_vision_gap_max'] = 0
            features['st05_out_of_spec_rate'] = 0
        
        # Temperature features
        temp_result = await conn.fetchrow("""
            SELECT AVG(temperature_c) as avg_temp,
                   MAX(temperature_c) - MIN(temperature_c) as temp_range
            FROM dispense_measurement
            WHERE measured_at BETWEEN $1 AND $2
        """, start_time, end_time)
        
        features['st05_temp_avg'] = temp_result['avg_temp'] if temp_result else 22.0
        features['st05_temp_trend'] = temp_result['temp_range'] if temp_result else 0
        
        # Calculate drift (simplified)
        features['st05_pump_drift'] = 0  # Would calculate from time series
        features['st05_entry_delay'] = 0  # Would calculate from timestamps
        
        return features
    
    async def _extract_wettability_features(self, conn, start_time, end_time) -> Dict[str, float]:
        """Extract wettability-related features"""
        features = {}
        
        result = await conn.fetchrow("""
            SELECT 
                AVG(wettability_angle_deg) as avg_angle,
                MAX(wettability_angle_deg) as max_angle,
                COUNT(*) FILTER (WHERE wettability_risk_flag = true) as risk_count,
                COUNT(*) as total_count,
                AVG(plasma_to_dispense_ms) as avg_delay,
                MAX(plasma_to_dispense_ms) as max_delay
            FROM dispense_measurement
            WHERE measured_at BETWEEN $1 AND $2
            AND wettability_angle_deg IS NOT NULL
        """, start_time, end_time)
        
        if result and result['total_count'] > 0:
            features['wettability_avg_angle'] = result['avg_angle'] or 45.0
            features['wettability_max_angle'] = result['max_angle'] or 50.0
            features['wettability_risk_rate'] = result['risk_count'] / result['total_count']
            features['plasma_to_dispense_avg'] = (result['avg_delay'] or 30000) / 1000  # Convert to seconds
            features['plasma_to_dispense_max'] = (result['max_delay'] or 60000) / 1000
            features['buffer_time_ratio'] = features['plasma_to_dispense_avg'] / 180  # Ratio to critical time
        else:
            # Default values
            features['wettability_avg_angle'] = 45.0
            features['wettability_max_angle'] = 50.0
            features['wettability_risk_rate'] = 0
            features['plasma_to_dispense_avg'] = 30
            features['plasma_to_dispense_max'] = 60
            features['buffer_time_ratio'] = 0.17
        
        return features
    
    # Simplified implementations for other stations
    async def _extract_st02_features(self, conn, start_time, end_time) -> Dict[str, float]:
        return {
            'st02_avg_force': 150.0,
            'st02_max_force': 160.0,
            'st02_force_std': 5.0,
            'st02_anomaly_score': 0.1,
            'st02_curve_peaks': 1.0,
            'st02_success_rate': 0.98
        }
    
    async def _extract_st03_features(self, conn, start_time, end_time) -> Dict[str, float]:
        return {
            'st03_feeder1_rate': 0.95,
            'st03_feeder2_rate': 0.93,
            'st03_feeder3_rate': 0.92,
            'st03_min_feed_rate': 0.92,
            'st03_feed_variability': 0.02,
            'st03_jam_risk': 0.1
        }
    
    async def _extract_st04_features(self, conn, start_time, end_time) -> Dict[str, float]:
        return {
            'st04_avg_power': 200.0,
            'st04_power_std': 10.0,
            'st04_avg_duration': 1000.0,
            'st04_duration_std': 50.0,
            'st04_avg_dose': 200.0,
            'st04_dose_std': 15.0,
            'st04_treatment_rate': 0.99,
            'st04_exit_delay': 0.5
        }
    
    async def _extract_st06_features(self, conn, start_time, end_time) -> Dict[str, float]:
        return {
            'st06_avg_torque': 3.0,
            'st06_torque_std': 0.1,
            'st06_success_rate': 0.98,
            'st06_reject_rate': 0.02
        }
    
    async def _extract_st07_features(self, conn, start_time, end_time) -> Dict[str, float]:
        return {
            'st07_vision_pass_rate': 0.95,
            'st07_reject_v01': 0.02,
            'st07_reject_v02': 0.02,
            'st07_reject_c01': 0.01
        }
    
    def _extract_environmental_features(self, start_time, end_time) -> Dict[str, float]:
        """Extract environmental and temporal features"""
        avg_time = start_time + (end_time - start_time) / 2
        
        return {
            'hour_of_day': avg_time.hour / 24.0,
            'day_of_week': avg_time.weekday() / 7.0,
            'shift_id': self._get_shift_id(avg_time.hour) / 3.0,
            'operator_changes': 0,  # Would track from events
            'ambient_conditions': 0.5  # Normalized ambient score
        }
    
    def _get_shift_id(self, hour: int) -> int:
        """Get shift ID from hour (1=morning, 2=afternoon, 3=night)"""
        if 6 <= hour < 14:
            return 1
        elif 14 <= hour < 22:
            return 2
        else:
            return 3
    
    def _normalize_features(self, features: np.ndarray) -> np.ndarray:
        """Normalize features using stored statistics"""
        normalized = np.zeros_like(features)
        
        for i, feature_name in enumerate(FEATURE_NAMES):
            if feature_name in self.feature_stats:
                mean, std = self.feature_stats[feature_name]
                if std > 0:
                    normalized[i] = (features[i] - mean) / std
                else:
                    normalized[i] = features[i] - mean
            else:
                normalized[i] = features[i]
        
        # Clip to reasonable range
        normalized = np.clip(normalized, -5, 5)
        
        return normalized