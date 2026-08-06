"""
V-STAR Prediction Service
FastAPI-based prediction and RAG service for cosmetic manufacturing
"""

from fastapi import FastAPI, HTTPException, BackgroundTasks
from fastapi.responses import StreamingResponse
from fastapi.openapi.utils import get_openapi
from contextlib import asynccontextmanager
import asyncio
import json
import logging
from datetime import datetime, timedelta
from typing import List, Dict, Any, Optional

from app.models.predictors import (
    DispenseDriftPredictor,
    CapFeederJamPredictor,
    WettabilityPredictor,
    TactAnomalyPredictor
)
from app.models.features import FeatureExtractor
from app.training.rag import MeasurementRAG
from app.api.schemas import (
    PredictionRequest,
    PredictionResponse,
    DiagnosisCard,
    CalibrationRequest
)
from app.database import get_db_connection, init_db

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger(__name__)

# Global instances
feature_extractor = None
predictors = {}
rag_engine = None
prediction_loop_task = None

@asynccontextmanager
async def lifespan(app: FastAPI):
    """Startup and shutdown events"""
    global feature_extractor, predictors, rag_engine, prediction_loop_task
    
    # Startup
    logger.info("Initializing prediction service...")
    await init_db()
    
    feature_extractor = FeatureExtractor()
    predictors = {
        'P1': DispenseDriftPredictor(),
        'P2': CapFeederJamPredictor(),
        'P3': WettabilityPredictor(),
        'P4': TactAnomalyPredictor()
    }
    
    rag_engine = MeasurementRAG()
    await rag_engine.initialize()
    
    # Start prediction loop
    prediction_loop_task = asyncio.create_task(prediction_loop())
    
    logger.info("Prediction service initialized")
    
    yield
    
    # Shutdown
    logger.info("Shutting down prediction service...")
    if prediction_loop_task:
        prediction_loop_task.cancel()
    
app = FastAPI(
    title="V-STAR Prediction Service",
    description="AI-powered predictive maintenance and quality assurance for cosmetic cartridge assembly",
    version="1.0.0",
    lifespan=lifespan,
    docs_url="/docs",
    redoc_url="/redoc",
    openapi_url="/openapi.json"
)

def custom_openapi():
    if app.openapi_schema:
        return app.openapi_schema
    openapi_schema = get_openapi(
        title="V-STAR Prediction Service API",
        version="1.0.0",
        description="Machine learning predictions for cosmetic manufacturing processes",
        routes=app.routes,
    )
    openapi_schema["info"]["x-logo"] = {
        "url": "https://vstar.bruin.kr/logo.png"
    }
    app.openapi_schema = openapi_schema
    return app.openapi_schema

app.openapi = custom_openapi

async def prediction_loop():
    """Main prediction cycle - runs every 30 seconds"""
    while True:
        try:
            await asyncio.sleep(30)
            await run_predictions()
        except asyncio.CancelledError:
            break
        except Exception as e:
            logger.error(f"Error in prediction loop: {e}")

async def run_predictions():
    """Execute all predictors and publish results"""
    async with get_db_connection() as conn:
        # Extract current features
        features = await feature_extractor.extract_current_window(conn)
        
        if features is None:
            logger.warning("No data available for predictions")
            return
        
        predictions = []
        
        # Run each predictor
        for predictor_id, predictor in predictors.items():
            try:
                result = await predictor.predict(features, conn)
                
                # Ensure required fields
                if not result.get('drivers'):
                    result['drivers'] = predictor.get_default_drivers()
                if not result.get('recommendation'):
                    result['recommendation'] = predictor.get_default_recommendation()
                
                predictions.append({
                    'type': predictor_id,
                    'confidence': result.get('confidence', 0.5),
                    'risk_score': result.get('risk_score', 0),
                    'drivers': result['drivers'],
                    'recommendation': result['recommendation'],
                    'timestamp': datetime.utcnow().isoformat()
                })
                
            except Exception as e:
                logger.error(f"Predictor {predictor_id} failed: {e}")
                predictions.append({
                    'type': predictor_id,
                    'confidence': 0,
                    'risk_score': 0,
                    'drivers': ['Error in prediction'],
                    'recommendation': 'Check system logs',
                    'error': str(e)
                })
        
        # Store predictions
        await store_predictions(conn, predictions)
        
        # Trigger SSE update
        await broadcast_predictions(predictions)

async def store_predictions(conn, predictions):
    """Store predictions in database"""
    for pred in predictions:
        await conn.execute("""
            INSERT INTO prediction_result 
            (prediction_type, confidence, risk_score, drivers, recommendation, model_version)
            VALUES ($1, $2, $3, $4, $5, $6)
        """, 
            pred['type'],
            pred['confidence'],
            pred['risk_score'],
            json.dumps(pred['drivers']),
            pred['recommendation'],
            '1.0.0'
        )

async def broadcast_predictions(predictions):
    """Send predictions to SSE clients"""
    # Implementation depends on SSE setup
    pass

@app.get("/health")
async def health_check():
    """Health check endpoint"""
    return {"status": "healthy", "timestamp": datetime.utcnow().isoformat()}

@app.get("/diagnosis/current")
async def get_current_diagnosis():
    """Get current diagnosis with all predictions and RAG insights"""
    async with get_db_connection() as conn:
        # Get latest predictions
        predictions = await conn.fetch("""
            SELECT * FROM prediction_result
            WHERE created_at > NOW() - INTERVAL '5 minutes'
            ORDER BY created_at DESC
            LIMIT 4
        """)
        
        # Get RAG insights
        features = await feature_extractor.extract_current_window(conn)
        rag_results = await rag_engine.search_similar_situations(features, conn)
        
        # Compose diagnosis card
        diagnosis = {
            "timestamp": datetime.utcnow().isoformat(),
            "predictions": [
                {
                    "type": p['prediction_type'],
                    "confidence": float(p['confidence']),
                    "risk_score": float(p['risk_score']),
                    "drivers": json.loads(p['drivers']),
                    "recommendation": p['recommendation']
                }
                for p in predictions
            ],
            "historical_matches": rag_results.get('matches', []),
            "empirical_risk": rag_results.get('empirical_risk', 0),
            "confidence_level": determine_confidence_level(rag_results),
            "narrative": await compose_narrative(predictions, rag_results)
        }
        
        return diagnosis

def determine_confidence_level(rag_results):
    """Determine confidence level based on historical matches"""
    match_count = len(rag_results.get('matches', []))
    if match_count >= 10:
        return "high"
    elif match_count >= 5:
        return "medium"
    else:
        return "low"

async def compose_narrative(predictions, rag_results):
    """Compose human-readable narrative (with LLM fallback)"""
    # Template-based fallback
    narrative_parts = []
    
    for pred in predictions:
        if pred['risk_score'] > 0.7:
            narrative_parts.append(
                f"{pred['type']}: High risk detected ({pred['risk_score']:.2f}). "
                f"Main drivers: {', '.join(pred['drivers'][:2])}. "
                f"Action: {pred['recommendation']}"
            )
    
    if rag_results.get('empirical_risk', 0) > 0.5:
        narrative_parts.append(
            f"Historical analysis shows {rag_results['empirical_risk']:.1%} "
            f"probability of issue based on {len(rag_results.get('matches', []))} similar cases."
        )
    
    if not narrative_parts:
        narrative_parts.append("All systems operating within normal parameters.")
    
    return " ".join(narrative_parts)

@app.post("/calibrate/wettability")
async def calibrate_wettability(request: CalibrationRequest):
    """Calibrate wettability model parameters"""
    async with get_db_connection() as conn:
        # Update wettability parameters
        await predictors['P3'].calibrate(
            request.theta_infinity,
            request.tau,
            request.dose_params
        )
        
        return {"status": "calibrated", "parameters": request.dict()}

@app.get("/validate/wettability")
async def validate_wettability():
    """Validate wettability predictions against actual outcomes"""
    async with get_db_connection() as conn:
        # Get recent predictions and outcomes
        validation_data = await conn.fetch("""
            SELECT 
                d.wettability_angle_deg as predicted_angle,
                d.pump_ml - d.vision_ml as pump_vision_gap,
                d.wettability_risk_flag
            FROM dispense_measurement d
            WHERE d.measured_at > NOW() - INTERVAL '7 days'
            AND d.wettability_angle_deg IS NOT NULL
        """)
        
        if not validation_data:
            return {"error": "Insufficient data for validation"}
        
        # Calculate correlation
        import numpy as np
        angles = [float(d['predicted_angle']) for d in validation_data]
        gaps = [float(d['pump_vision_gap']) for d in validation_data if d['pump_vision_gap']]
        
        if len(gaps) < 10:
            return {"error": "Insufficient data for correlation"}
        
        correlation = np.corrcoef(angles[:len(gaps)], gaps)[0, 1]
        
        return {
            "correlation": float(correlation),
            "sample_size": len(gaps),
            "validation_passed": abs(correlation) > 0.3,
            "recommendation": "Increase threshold angle" if correlation > 0.5 else "Model parameters acceptable"
        }

@app.get("/stream/predictions")
async def stream_predictions():
    """Server-sent events endpoint for real-time predictions"""
    async def event_generator():
        while True:
            # Get latest prediction
            async with get_db_connection() as conn:
                latest = await conn.fetchrow("""
                    SELECT * FROM prediction_result
                    ORDER BY created_at DESC
                    LIMIT 1
                """)
                
                if latest:
                    data = {
                        "type": latest['prediction_type'],
                        "confidence": float(latest['confidence']),
                        "risk_score": float(latest['risk_score']),
                        "timestamp": latest['created_at'].isoformat()
                    }
                    yield f"data: {json.dumps(data)}\n\n"
            
            await asyncio.sleep(5)
    
    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream"
    )

@app.post("/backfill/outcomes")
async def backfill_outcomes():
    """Backfill outcome labels for RAG training"""
    async with get_db_connection() as conn:
        # Find measurement windows without outcomes
        windows = await conn.fetch("""
            SELECT * FROM measurement_window
            WHERE outcome_label IS NULL
            AND window_end < NOW() - INTERVAL '30 minutes'
            ORDER BY window_end DESC
            LIMIT 100
        """)
        
        updated = 0
        for window in windows:
            # Check for events in the following 30 minutes
            events = await conn.fetch("""
                SELECT event_type, category 
                FROM production_event
                WHERE started_at BETWEEN $1 AND $2
            """, window['window_end'], window['window_end'] + timedelta(minutes=30))
            
            if events:
                # Classify outcome
                severity = 0
                label = "normal"
                
                for event in events:
                    if event['event_type'] == 'DOWNTIME':
                        if event['category'] == 'EQUIPMENT_FAILURE':
                            severity = max(severity, 3)
                            label = "equipment_failure"
                        elif event['category'] == 'QUALITY_ISSUE':
                            severity = max(severity, 2)
                            label = "quality_issue"
                
                # Update window
                await conn.execute("""
                    UPDATE measurement_window
                    SET outcome_label = $1, outcome_severity = $2
                    WHERE id = $3
                """, label, severity, window['id'])
                
                updated += 1
        
        return {"backfilled": updated, "total_windows": len(windows)}

if __name__ == "__main__":
    import uvicorn
    uvicorn.run(app, host="0.0.0.0", port=8000)