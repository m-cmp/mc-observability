import logging
import re
import time

# from langgraph.checkpoint.mysql.aio import AIOMySQLSaver
import aiosqlite
from langchain.agents import create_agent
from langchain_core.language_models import BaseChatModel
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app.core.graph import create_conversation_graph
from app.core.prompts.prompt_factory import PromptFactory
from config.ConfigManager import ConfigManager

logger = logging.getLogger(__name__)


class MCPContext:
    def __init__(self, mcp_manager, analysis_type: str | None = None):
        self.config = ConfigManager()
        # Each aiosqlite connection runs its own thread; aclose() ends it when the request is done.
        self._checkpoint_conn = aiosqlite.connect("checkpoints/checkpoints.sqlite", check_same_thread=False)
        self.memory = AsyncSqliteSaver(self._checkpoint_conn)
        self.mcp_manager = mcp_manager
        self.analysis_type = analysis_type
        self.tools = None
        self.agent = None
        self.query_metadata = {
            "queries_executed": [],
            "total_execution_time": 0.0,
            "tool_calls_count": 0,
            "databases_accessed": set(),
        }
        if analysis_type is not None:
            self.prompt_service = PromptFactory.create_prompt_service(analysis_type, self.config)

    # Todo
    # def _build_db_uri(self):
    #     db_info = self.config.get_db_config()
    #     self.uri = f'mysql://{db_info['user']}:{db_info['pw']}@{db_info['url']}/{db_info['db']}'

    def reset_metadata(self):
        """Initialize metadata when starting a new query"""
        self.query_metadata = {
            "queries_executed": [],
            "total_execution_time": 0.0,
            "tool_calls_count": 0,
            "databases_accessed": set(),
        }

    def track_query_execution(self, query: str, execution_time: float, database: str | None = None):
        """Track query execution information"""
        self.query_metadata["queries_executed"].append(query)
        self.query_metadata["total_execution_time"] += execution_time
        self.query_metadata["tool_calls_count"] += 1

        if database:
            self.query_metadata["databases_accessed"].add(database)

    def get_metadata_summary(self):
        """Return metadata collected so far"""
        return {
            "queries_executed": self.query_metadata["queries_executed"],
            "total_execution_time": round(self.query_metadata["total_execution_time"], 3),
            "tool_calls_count": self.query_metadata["tool_calls_count"],
            "databases_accessed": list(self.query_metadata["databases_accessed"]),
        }

    async def get_agent(self, llm: BaseChatModel):
        try:
            # A failing tool call (e.g. a table the model guessed wrong) goes back to the model
            # as the tool's reply so it can correct itself, instead of failing the whole request.
            # Copies keep the cached tools that RCA uses unchanged.
            self.tools = [
                tool.model_copy(update={"handle_tool_error": True}) for tool in (self.mcp_manager.get_all_tools() or [])
            ]
            logger.info(f"Using {len(self.tools)} tools from multi-MCP environment")

            if self.analysis_type == "log":
                llm_with_tools = llm.bind_tools(tools=self.tools)
                self.agent = await create_conversation_graph(
                    llm=llm_with_tools, tools=self.tools, config=self.config, checkpointer=self.memory
                )
            else:
                self.agent = create_agent(model=llm, tools=self.tools, checkpointer=self.memory)
        except Exception as e:
            logger.error(f"Failed to initialize agent: {e}")
            raise

    async def _build_prompt(self, session_id: str, user_message: str):
        """Build prompt using the appropriate prompt service based on analysis type."""
        history = await self.get_chat_history(session_id)
        msg_count = 0
        if history:
            channel_values = history.get("channel_values", {})
            msg_count = len(channel_values.get("messages", []))

        return self.prompt_service.build_prompt(session_id, user_message, msg_count)

    async def aquery(self, session_id: str, messages: str):
        self.reset_metadata()
        start_time = time.time()

        config = self.create_config(session_id)
        prompt = await self._build_prompt(session_id, messages)

        response = await self.agent.ainvoke({"messages": prompt}, config=config)

        total_time = time.time() - start_time
        self.query_metadata["total_execution_time"] = round(total_time, 3)

        self._extract_tool_calls_from_response(response)

        return response

    def _extract_tool_calls_from_response(self, response):
        """Extract tool call information from LangGraph response.
        Policy change: queries_executed includes only pure query strings.
        - Regex extraction from message.content is disabled
        - Collect only from query/influxql_query/sql_query keys in tool_calls.args
        - Remove leading/trailing whitespace and duplicates
        """
        try:
            messages = response.get("messages", [])
            # The checkpointer returns the whole session, so count only this turn: the
            # messages after the last user message.
            last_human = max((i for i, m in enumerate(messages) if getattr(m, "type", None) == "human"), default=-1)
            messages = messages[last_human + 1 :]
            logger.debug(f"Extracting from {len(messages)} messages")

            for message in messages:
                logger.debug(f"Message type: {getattr(message, 'type', 'unknown')}")

                # Each call is counted once, from the AI message that requested it; its tool
                # reply is not counted again.
                if hasattr(message, "type") and message.type == "ai":
                    if hasattr(message, "tool_calls") and message.tool_calls:
                        tool_calls = message.tool_calls
                        try:
                            tc_len = len(tool_calls)
                        except Exception:
                            tc_len = 0
                        self.query_metadata["tool_calls_count"] += tc_len
                        logger.debug(f"Found {tc_len} tool calls in AI message")

                        for tool_call in tool_calls:
                            call_name = None
                            if isinstance(tool_call, dict):
                                call_name = tool_call.get("name")
                                if not call_name:
                                    fn = tool_call.get("function")
                                    if isinstance(fn, dict):
                                        call_name = fn.get("name")
                            elif hasattr(tool_call, "name"):
                                call_name = tool_call.name

                            inferred_db = None
                            if isinstance(call_name, str):
                                name_lower = call_name.lower()
                                influx_tools = {
                                    "execute_influxql",
                                    "get_time_window_summary",
                                    "get_last_data_point_timestamp",
                                    "get_measurement_schema",
                                    "get_tag_values",
                                    "list_measurements",
                                    "list_influxdb_databases",
                                }
                                maria_tools = {
                                    "execute_sql",
                                    "query_sql",
                                    "list_databases",
                                    "list_mariadb_databases",
                                    "list_tables",
                                    "get_table_schema",
                                    "get_table_schema_with_relations",
                                }
                                grafana_tools = {
                                    "query_loki_logs",
                                    "list_loki_label_names",
                                    "list_loki_label_values",
                                    "query_loki_stats",
                                    "list_datasources",
                                    "get_datasource_by_uid",
                                    "get_datasource_by_name",
                                    "generate_deeplink",
                                }
                                if ("influx" in name_lower) or (call_name in influx_tools):
                                    inferred_db = "InfluxDB"
                                elif ("maria" in name_lower) or ("mysql" in name_lower) or (call_name in maria_tools):
                                    inferred_db = "MariaDB"
                                elif ("grafana" in name_lower) or (call_name in grafana_tools):
                                    inferred_db = "Grafana"

                            args_dict = None
                            if isinstance(tool_call, dict):
                                args_dict = tool_call.get("args") or tool_call.get("arguments")
                                if args_dict is None:
                                    fn = tool_call.get("function")
                                    if isinstance(fn, dict):
                                        args_dict = fn.get("arguments")
                            elif hasattr(tool_call, "args"):
                                args_val = tool_call.args
                                if args_val is not None:
                                    args_dict = args_val

                            if isinstance(args_dict, str):
                                try:
                                    import json as _json

                                    parsed = _json.loads(args_dict)
                                    if isinstance(parsed, dict):
                                        args_dict = parsed
                                except Exception:
                                    args_dict = None

                            # A schema or listing call reads the database too, not only a query.
                            if inferred_db:
                                self.query_metadata["databases_accessed"].add(inferred_db)

                            if isinstance(args_dict, dict):
                                for key, value in args_dict.items():
                                    if (
                                        key
                                        and isinstance(key, str)
                                        and key.lower() in ("query", "influxql_query", "sql_query", "logql")
                                        and isinstance(value, str)
                                    ):
                                        q = value.strip()
                                        q = re.sub(r"\s+", " ", q)
                                        if q and q not in self.query_metadata["queries_executed"]:
                                            self.query_metadata["queries_executed"].append(q)
                                            logger.debug(f"Captured query: {q[:160]}...")

            logger.debug(f"Final metadata: {self.query_metadata}")

        except Exception as e:
            logger.error(f"Error extracting tool calls: {e}")
            import traceback

            traceback.print_exc()

    @staticmethod
    def create_config(session_id):
        return {"configurable": {"thread_id": f"{session_id}", "checkpoint_ns": ""}}

    async def aclose(self):
        """Close the checkpoint connection and end its thread."""
        await self._checkpoint_conn.close()

    async def get_chat_history(self, session_id):
        config = self.create_config(session_id)
        checkpoint = await self.memory.aget(config)
        return checkpoint
