#!/usr/bin/env python3
"""
V-STAR PLC Simulator
OPC UA server simulating real PLC for development
"""

import asyncio
import logging
import random
import time
from datetime import datetime, timedelta
from typing import Dict, List, Any, Optional
import argparse
import json

from asyncua import Server, ua
from asyncua.common.methods import uamethod
from aiohttp import web
import numpy as np

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)


class PlcSimulator:
    def __init__(self, tact_time_ms: int = 5400):
        self.tact_time_ms = tact_time_ms
        self.server: Optional[Server] = None
        self.nodes: Dict[str, Any] = {}
        self.production_state = {
            'units_produced': 0,
            'current_unit_id': None,
            'line_running': True,
            'index_position': 0,
            'stations': self._init_stations(),
            'scenarios': []
        }
        self.start_time = datetime.now()
        self.http_app = web.Application()
        self.setup_http_routes()
    
    def _init_stations(self) -> Dict[str, Dict]:
        """Initialize station states"""
        return {
            'ST01': {'unit_present': False, 'processing': False},
            'ST02': {'unit_present': False, 'insert_force': 0.0, 'curve_buffer': []},
            'ST03': {'unit_present': False, 'cap_present': False, 
                    'feeder1_rate': 95.0, 'feeder2_rate': 93.0, 'feeder3_rate': 92.0},
            'ST04': {'unit_present': False, 'plasma_power': 0, 'plasma_duration': 0,
                    'exit_timestamp': None},
            'ST05': {'unit_present': False, 'entry_timestamp': None,
                    'channels': {i: {'pump_ml': 0.0, 'vision_ml': 0.0} for i in range(1, 6)},
                    'solution_temp': 22.0},
            'ST06': {'unit_present': False, 'capping_torque': 0.0, 'capping_result': False},
            'ST07': {'unit_present': False, 'vision_result': False, 'reject_code': ''}
        }
    
    def setup_http_routes(self):
        """Setup HTTP endpoints for scenario injection"""
        self.http_app.router.add_post('/scenario', self.inject_scenario)
        self.http_app.router.add_get('/status', self.get_status)
        self.http_app.router.add_post('/control', self.control_line)
    
    async def start(self):
        """Start OPC UA server and HTTP API"""
        self.server = Server()
        await self.server.init()
        self.server.set_endpoint("opc.tcp://0.0.0.0:4840/vstar/")
        self.server.set_server_name("V-STAR PLC Simulator")
        
        # Setup namespace
        uri = "http://vstar.bruin.kr"
        idx = await self.server.register_namespace(uri)
        
        # Create object structure
        objects = self.server.get_objects_node()
        plc = await objects.add_object(idx, "PLC")
        
        # Create all tags from catalog
        await self.create_tags(plc, idx)
        
        # Start server
        await self.server.start()
        logger.info("OPC UA Server started at opc.tcp://0.0.0.0:4840/vstar/")
        
        # Start HTTP server
        runner = web.AppRunner(self.http_app)
        await runner.setup()
        site = web.TCPSite(runner, '0.0.0.0', 4841)
        await site.start()
        logger.info("HTTP API started at http://0.0.0.0:4841")
        
        # Start simulation loops
        asyncio.create_task(self.production_loop())
        asyncio.create_task(self.update_loop())
        asyncio.create_task(self.scenario_processor())
    
    async def _add_tag(self, parent, idx, key, browse_name, value, vartype):
        """Create a variable whose NodeId matches the tag catalog exactly.

        The catalog is the interface contract with the control-panel vendor:
        every tag is addressed as ns=<idx>;s=<KEY>. Letting the server assign
        numeric NodeIds instead would make this simulator a poor stand-in for
        real equipment — the edge gateway resolves nodes by the contracted
        string id, and against auto-numbered nodes every subscription comes back
        Bad_NodeIdUnknown. The failure is silent: items are "created", no values
        ever arrive, and an idle line looks exactly the same.
        """
        node = await parent.add_variable(
            ua.NodeId(key, idx), browse_name, value, vartype)
        self.nodes[key] = node
        return node

    async def create_tags(self, parent, idx):
        """Create OPC UA tags based on TagCatalog"""

        # Line-level tags
        line = await parent.add_object(idx, "LINE")
        await self._add_tag(line, idx, 'LINE.IndexDoneTrigger',
                            "IndexDoneTrigger", False, ua.VariantType.Boolean)
        await self._add_tag(line, idx, 'LINE.CurrentTactMs',
                            "CurrentTactMs", self.tact_time_ms, ua.VariantType.Int32)
        await self._add_tag(line, idx, 'LINE.UnitsProduced',
                            "UnitsProduced", 0, ua.VariantType.Int32)

        # Unit tracking
        unit = await parent.add_object(idx, "UNIT")
        await self._add_tag(unit, idx, 'UNIT.CurrentId',
                            "CurrentId", "", ua.VariantType.String)
        await self._add_tag(unit, idx, 'UNIT.ShiftRegister',
                            "ShiftRegister", "", ua.VariantType.String)

        # Station tags
        for station_id in ['ST01', 'ST02', 'ST03', 'ST04', 'ST05', 'ST06', 'ST07']:
            station = await parent.add_object(idx, station_id)

            if station_id == 'ST01':
                await self._add_tag(station, idx, f'{station_id}.UnitPresent',
                                    "UnitPresent", False, ua.VariantType.Boolean)

            elif station_id == 'ST02':
                await self._add_tag(station, idx, f'{station_id}.InsertForce',
                                    "InsertForce", 0.0, ua.VariantType.Double)
                await self._add_tag(station, idx, f'{station_id}.CurveBuffer',
                                    "CurveBuffer", [], ua.VariantType.Double)

            elif station_id == 'ST03':
                await self._add_tag(station, idx, f'{station_id}.CapPresent',
                                    "CapPresent", False, ua.VariantType.Boolean)
                for i in range(1, 4):
                    await self._add_tag(station, idx, f'{station_id}.Feeder{i}FeedRate',
                                        f"Feeder{i}FeedRate", 95.0, ua.VariantType.Double)

            elif station_id == 'ST04':
                await self._add_tag(station, idx, f'{station_id}.PlasmaPower',
                                    "PlasmaPower", 0, ua.VariantType.Int32)
                await self._add_tag(station, idx, f'{station_id}.PlasmaDuration',
                                    "PlasmaDuration", 0, ua.VariantType.Int32)
                await self._add_tag(station, idx, f'{station_id}.ExitTimestamp',
                                    "ExitTimestamp", "", ua.VariantType.String)

            elif station_id == 'ST05':
                await self._add_tag(station, idx, f'{station_id}.EntryTimestamp',
                                    "EntryTimestamp", "", ua.VariantType.String)
                await self._add_tag(station, idx, f'{station_id}.ActiveChannel',
                                    "ActiveChannel", 1, ua.VariantType.Int32)
                for ch in range(1, 6):
                    await self._add_tag(station, idx, f'{station_id}.Ch{ch}.PumpVolume',
                                        f"Ch{ch}.PumpVolume", 0.0, ua.VariantType.Double)
                    await self._add_tag(station, idx, f'{station_id}.Ch{ch}.VisionVolume',
                                        f"Ch{ch}.VisionVolume", 0.0, ua.VariantType.Double)
                await self._add_tag(station, idx, f'{station_id}.SolutionTemp',
                                    "SolutionTemp", 22.0, ua.VariantType.Double)

            elif station_id == 'ST06':
                await self._add_tag(station, idx, f'{station_id}.CappingTorque',
                                    "CappingTorque", 0.0, ua.VariantType.Double)
                await self._add_tag(station, idx, f'{station_id}.CappingResult',
                                    "CappingResult", False, ua.VariantType.Boolean)

            elif station_id == 'ST07':
                await self._add_tag(station, idx, f'{station_id}.VisionResult',
                                    "VisionResult", False, ua.VariantType.Boolean)
                await self._add_tag(station, idx, f'{station_id}.RejectCode',
                                    "RejectCode", "", ua.VariantType.String)

        # Make nodes writable for simulation
        for node in self.nodes.values():
            await node.set_writable()
    
    async def production_loop(self):
        """Main production simulation loop"""
        while True:
            if self.production_state['line_running']:
                # Generate new unit
                unit_id = f"C{datetime.now().strftime('%Y%m%d')}-{self.production_state['units_produced']:04d}"
                self.production_state['current_unit_id'] = unit_id
                
                # Update unit ID
                await self.nodes['UNIT.CurrentId'].write_value(unit_id)
                
                # Simulate unit through stations
                await self.simulate_unit_cycle(unit_id)
                
                # Increment production count
                self.production_state['units_produced'] += 1
                await self.nodes['LINE.UnitsProduced'].write_value(
                    self.production_state['units_produced'], ua.VariantType.Int32)
                
                # Wait for tact time
                await asyncio.sleep(self.tact_time_ms / 1000)
            else:
                await asyncio.sleep(1)
    
    async def simulate_unit_cycle(self, unit_id: str):
        """Simulate a unit going through all stations"""
        
        # ST01: Loading
        await self.process_station('ST01', unit_id, self.simulate_loading)
        
        # ST02: Insert
        await self.process_station('ST02', unit_id, self.simulate_insert)
        
        # ST03: Cap Supply
        await self.process_station('ST03', unit_id, self.simulate_cap_supply)
        
        # ST04: Plasma
        await self.process_station('ST04', unit_id, self.simulate_plasma)
        
        # ST05: Dispense
        await self.process_station('ST05', unit_id, self.simulate_dispense)
        
        # ST06: Capping
        await self.process_station('ST06', unit_id, self.simulate_capping)
        
        # ST07: Inspection
        await self.process_station('ST07', unit_id, self.simulate_inspection)
        
        # Trigger index done
        await self.trigger_index_done()
    
    async def process_station(self, station_id: str, unit_id: str, process_func):
        """Process unit at a station"""
        # Set unit present
        self.production_state['stations'][station_id]['unit_present'] = True
        if f'{station_id}.UnitPresent' in self.nodes:
            await self.nodes[f'{station_id}.UnitPresent'].write_value(True)
        
        # Process
        await process_func(station_id, unit_id)
        
        # Clear unit present
        self.production_state['stations'][station_id]['unit_present'] = False
        if f'{station_id}.UnitPresent' in self.nodes:
            await self.nodes[f'{station_id}.UnitPresent'].write_value(False)
    
    async def simulate_loading(self, station_id: str, unit_id: str):
        """Simulate ST01 loading"""
        await asyncio.sleep(0.5)
    
    async def simulate_insert(self, station_id: str, unit_id: str):
        """Simulate ST02 body/vessel insert"""
        # Generate force curve
        curve = self.generate_force_curve()
        peak_force = max(curve)
        
        await self.nodes[f'{station_id}.InsertForce'].write_value(peak_force)
        await self.nodes[f'{station_id}.CurveBuffer'].write_value(curve.tolist())
        
        self.production_state['stations'][station_id]['insert_force'] = peak_force
        self.production_state['stations'][station_id]['curve_buffer'] = curve.tolist()
        
        await asyncio.sleep(0.8)
    
    def generate_force_curve(self) -> np.ndarray:
        """Generate realistic force curve"""
        t = np.linspace(0, 1, 100)
        base = 150 * np.sin(np.pi * t) * np.exp(-2 * (t - 0.5)**2)
        noise = np.random.normal(0, 2, 100)
        return base + noise + random.uniform(-5, 5)
    
    async def simulate_cap_supply(self, station_id: str, unit_id: str):
        """Simulate ST03 cap supply"""
        # Check feeders
        for i in range(1, 4):
            rate = self.production_state['stations'][station_id][f'feeder{i}_rate']
            # Apply degradation from scenarios
            if 'cap_jam' in [s['type'] for s in self.production_state['scenarios']]:
                rate *= 0.95  # Degrade by 5%
            await self.nodes[f'{station_id}.Feeder{i}FeedRate'].write_value(rate)
        
        await self.nodes[f'{station_id}.CapPresent'].write_value(True)
        await asyncio.sleep(0.3)
    
    async def simulate_plasma(self, station_id: str, unit_id: str):
        """Simulate ST04 plasma treatment"""
        power = random.randint(180, 220)
        duration = random.randint(800, 1200)
        
        await self.nodes[f'{station_id}.PlasmaPower'].write_value(power, ua.VariantType.Int32)
        await self.nodes[f'{station_id}.PlasmaDuration'].write_value(duration, ua.VariantType.Int32)
        
        # Set exit timestamp
        exit_time = datetime.utcnow().isoformat() + 'Z'
        await self.nodes[f'{station_id}.ExitTimestamp'].write_value(exit_time)
        self.production_state['stations'][station_id]['exit_timestamp'] = exit_time
        
        await asyncio.sleep(duration / 1000)
    
    async def simulate_dispense(self, station_id: str, unit_id: str):
        """Simulate ST05 dispense"""
        # Set entry timestamp
        entry_time = datetime.utcnow().isoformat() + 'Z'
        await self.nodes[f'{station_id}.EntryTimestamp'].write_value(entry_time)
        
        # Calculate plasma to dispense time
        if self.production_state['stations']['ST04']['exit_timestamp']:
            exit_dt = datetime.fromisoformat(
                self.production_state['stations']['ST04']['exit_timestamp'].replace('Z', '+00:00'))
            entry_dt = datetime.fromisoformat(entry_time.replace('Z', '+00:00'))
            delay_ms = (entry_dt - exit_dt).total_seconds() * 1000
            
            # Apply downstream stop scenario if active
            if 'downstream_stop' in [s['type'] for s in self.production_state['scenarios']]:
                delay_ms += 180000  # Add 3 minutes
        
        # Which lane this unit is on. A cartridge passes through exactly one of
        # the five channels, and only the PLC knows which — the upper software
        # cannot infer it from the volumes, since all five nozzles fire on every
        # index. Without this tag published, channel attribution is a guess and
        # per-channel SPC collapses onto whichever channel happens to be read
        # first.
        active_channel = (self.production_state['units_produced'] % 5) + 1
        await self.nodes[f'{station_id}.ActiveChannel'].write_value(
            active_channel, ua.VariantType.Int32)

        # Simulate 5 channels
        for ch in range(1, 6):
            pump_ml = random.uniform(9.8, 10.2)
            vision_ml = pump_ml + random.uniform(-0.1, 0.1)

            # Apply drift scenario — only to the channel it names. Applying it to
            # every channel would make the fault indistinguishable from a
            # line-wide shift, and channel-independent drift is precisely what
            # the per-channel control charts exist to catch.
            for sc in self.production_state['scenarios']:
                if sc['type'] == 'dispense_drift' and sc.get('channel', 3) == ch:
                    pump_ml += sc.get('drift', 0)

            await self.nodes[f'{station_id}.Ch{ch}.PumpVolume'].write_value(pump_ml)
            await self.nodes[f'{station_id}.Ch{ch}.VisionVolume'].write_value(vision_ml)
        
        # Update solution temperature
        temp = 22.0 + random.uniform(-0.5, 0.5)
        await self.nodes[f'{station_id}.SolutionTemp'].write_value(temp)
        
        await asyncio.sleep(1.2)
    
    async def simulate_capping(self, station_id: str, unit_id: str):
        """Simulate ST06 capping"""
        torque = random.uniform(2.8, 3.2)
        result = random.random() > 0.02  # 98% success rate
        
        await self.nodes[f'{station_id}.CappingTorque'].write_value(torque)
        await self.nodes[f'{station_id}.CappingResult'].write_value(result)
        
        await asyncio.sleep(0.6)
    
    async def simulate_inspection(self, station_id: str, unit_id: str):
        """Simulate ST07 final inspection"""
        result = random.random() > 0.05  # 95% pass rate
        reject_code = "" if result else random.choice(["V01", "V02", "C01"])
        
        await self.nodes[f'{station_id}.VisionResult'].write_value(result)
        await self.nodes[f'{station_id}.RejectCode'].write_value(reject_code)
        
        await asyncio.sleep(0.4)
    
    async def trigger_index_done(self):
        """Trigger index done signal.

        The pulse must stay high for several OPC UA sampling intervals or the
        subscription will not see it at all. At a 50 ms sampling interval a 50 ms
        pulse sits right on the Nyquist limit and is missed in practice, which
        silently kills unit-level collection: no rising edge, no snapshot, no
        genealogy. 250 ms gives the collector five sampling opportunities.

        This is an interface requirement, not a simulator detail — the control
        panel must guarantee a minimum hold time for LINE.IndexDoneTrigger, and
        that minimum belongs in the tag specification.
        """
        await self.nodes['LINE.IndexDoneTrigger'].write_value(True)
        await asyncio.sleep(0.25)
        await self.nodes['LINE.IndexDoneTrigger'].write_value(False)
    
    async def update_loop(self):
        """Update dynamic values"""
        while True:
            # Update current tact time
            current_tact = self.tact_time_ms + random.randint(-100, 100)
            await self.nodes['LINE.CurrentTactMs'].write_value(current_tact, ua.VariantType.Int32)
            
            await asyncio.sleep(5)
    
    async def scenario_processor(self):
        """Process active scenarios"""
        while True:
            # Process each scenario
            for scenario in self.production_state['scenarios']:
                if scenario['type'] == 'cap_jam':
                    # Gradually degrade feeder rate
                    for i in range(1, 4):
                        current = self.production_state['stations']['ST03'][f'feeder{i}_rate']
                        self.production_state['stations']['ST03'][f'feeder{i}_rate'] = max(70, current - 0.5)
                
                elif scenario['type'] == 'dispense_drift':
                    # Increase drift over time
                    scenario['drift'] = scenario.get('drift', 0) + scenario.get('rate_per_min', 0.001) / 60
                
                elif scenario['type'] == 'downstream_stop':
                    # Stop line after specified time
                    if scenario.get('stop_at') and datetime.now() > scenario['stop_at']:
                        self.production_state['line_running'] = False
                        # Resume after stop duration
                        if datetime.now() > scenario['stop_at'] + timedelta(minutes=scenario.get('minutes', 3)):
                            self.production_state['line_running'] = True
                            self.production_state['scenarios'].remove(scenario)
            
            await asyncio.sleep(1)
    
    async def inject_scenario(self, request):
        """HTTP endpoint to inject scenarios"""
        data = await request.json()
        scenario_type = data.get('type')
        
        if scenario_type == 'cap_jam':
            self.production_state['scenarios'].append({
                'type': 'cap_jam',
                'started_at': datetime.now(),
                'at_minute': data.get('atMinute', 0)
            })
            return web.json_response({'status': 'Cap jam scenario injected'})
        
        elif scenario_type == 'dispense_drift':
            self.production_state['scenarios'].append({
                'type': 'dispense_drift',
                'channel': data.get('channel', 1),
                'rate_per_min': data.get('ratePerMin', 0.001),
                'drift': 0
            })
            return web.json_response({'status': 'Dispense drift scenario injected'})
        
        elif scenario_type == 'downstream_stop':
            self.production_state['scenarios'].append({
                'type': 'downstream_stop',
                'minutes': data.get('minutes', 3),
                'stop_at': datetime.now() + timedelta(seconds=10)
            })
            return web.json_response({'status': 'Downstream stop scenario injected'})
        
        elif scenario_type == 'plasma_mismatch':
            self.production_state['scenarios'].append({
                'type': 'plasma_mismatch'
            })
            return web.json_response({'status': 'Plasma mismatch scenario injected'})
        
        return web.json_response({'error': 'Unknown scenario type'}, status=400)
    
    async def get_status(self, request):
        """HTTP endpoint to get simulator status"""
        uptime = (datetime.now() - self.start_time).total_seconds()
        
        return web.json_response({
            'running': self.production_state['line_running'],
            'unitsProduced': self.production_state['units_produced'],
            'currentUnit': self.production_state['current_unit_id'],
            'tactTime': self.tact_time_ms,
            'uptime': uptime,
            'scenarios': [s['type'] for s in self.production_state['scenarios']]
        })
    
    async def control_line(self, request):
        """HTTP endpoint to control line"""
        data = await request.json()
        command = data.get('command')
        
        if command == 'start':
            self.production_state['line_running'] = True
            return web.json_response({'status': 'Line started'})
        
        elif command == 'stop':
            self.production_state['line_running'] = False
            return web.json_response({'status': 'Line stopped'})
        
        elif command == 'reset':
            self.production_state['units_produced'] = 0
            self.production_state['scenarios'] = []
            return web.json_response({'status': 'Line reset'})
        
        return web.json_response({'error': 'Unknown command'}, status=400)


async def main():
    parser = argparse.ArgumentParser(description='V-STAR PLC Simulator')
    parser.add_argument('--tact', type=int, default=5400, help='Tact time in milliseconds')
    args = parser.parse_args()
    
    simulator = PlcSimulator(tact_time_ms=args.tact)
    await simulator.start()
    
    # Keep running
    try:
        while True:
            await asyncio.sleep(1)
    except KeyboardInterrupt:
        logger.info("Shutting down simulator...")
        if simulator.server:
            await simulator.server.stop()


if __name__ == "__main__":
    asyncio.run(main())