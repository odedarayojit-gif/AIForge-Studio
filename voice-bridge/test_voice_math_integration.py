import json
import unittest
from unittest.mock import MagicMock, patch

import voice_bridge_v2 as vb


class VoiceMathIntegrationTests(unittest.TestCase):
    def test_tool_declaration_counts_remain_exact(self):
        self.assertEqual(len(vb.STANDARD_SESSION_TOOL_DECLARATIONS), 29)
        self.assertEqual(len(vb.WORKER_SESSION_TOOL_DECLARATIONS), 30)
        self.assertEqual(len(vb.CONFIGURED_TOOL_DECLARATIONS), 34)
        self.assertEqual(len(vb.REGISTERED_TOOL_HANDLERS), 34)

    def test_math_calculation_intent_detection_and_autonomous_exclusion(self):
        self.assertTrue(vb.is_math_calculation_intent("2 + 3 * 4"))
        self.assertTrue(vb.is_math_calculation_intent("Calculate factorial(10)"))
        self.assertTrue(vb.is_math_calculation_intent("Is 2147483647 prime?"))
        self.assertTrue(
            vb.is_math_calculation_intent(
                "Compare compound interest on 10000 at 6% for 10 years vs 8% for 7 years"
            )
        )
        self.assertFalse(vb.is_math_calculation_intent("Open YouTube and search Spring Boot"))

        # Math queries must not be misclassified as autonomous browser tasks
        self.assertFalse(vb.is_autonomous_task_intent("Calculate the mean of 10, 20, 30, 40"))
        self.assertFalse(
            vb.is_autonomous_task_intent(
                "Compare compound interest on 10000 at 6% for 10 years vs 8% for 7 years"
            )
        )
        # Explicit autonomous research remains True
        self.assertTrue(
            vb.is_autonomous_task_intent(
                "Research official Spring Boot REST documentation and summarize it with source links."
            )
        )

    def test_evaluate_math_via_backend_dispatches_authenticated_post(self):
        mock_response = MagicMock()
        mock_response.read.return_value = json.dumps(
            {
                "ok": True,
                "expression": "factorial(5)",
                "exactInteger": "120",
                "decimalValue": "120",
                "formattedAnswer": "Expression: `factorial(5)`\nExact Result: `120`",
            }
        ).encode("utf-8")
        mock_cm = MagicMock()
        mock_cm.__enter__.return_value = mock_response
        mock_cm.__exit__.return_value = False

        with patch("urllib.request.urlopen", return_value=mock_cm) as mock_urlopen:
            result = vb.evaluate_math_via_backend(
                "Calculate factorial(5)",
                base_url="http://localhost:8080",
                token="jwt-test-token",
            )

        self.assertTrue(result["ok"])
        self.assertEqual(result["exactInteger"], "120")
        req = mock_urlopen.call_args[0][0]
        self.assertEqual(req.full_url, "http://localhost:8080/api/v1/math/evaluate")
        self.assertEqual(req.get_method(), "POST")
        self.assertEqual(req.headers.get("Authorization"), "Bearer jwt-test-token")
        self.assertEqual(json.loads(req.data.decode("utf-8")), {"query": "Calculate factorial(5)"})


if __name__ == "__main__":
    unittest.main()
