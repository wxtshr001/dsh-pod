"""Regenerate the bundled 64-element QDQ ONNX model (requires onnx)."""

from pathlib import Path
from struct import pack

import onnx
from onnx import TensorProto, helper


def main():
    def value(name):
        return helper.make_tensor_value_info(name, TensorProto.FLOAT, [1, 64])

    def quantize(source, target):
        return helper.make_node("QuantizeLinear", [source, "scale", "zero"], [target])

    def dequantize(source, target):
        return helper.make_node("DequantizeLinear", [source, "scale", "zero"], [target])

    nodes = [
        quantize("a", "a_q"),
        dequantize("a_q", "a_dq"),
        quantize("b", "b_q"),
        dequantize("b_q", "b_dq"),
        helper.make_node("Add", ["a_dq", "b_dq"], ["sum_raw"]),
        quantize("sum_raw", "sum_q"),
        dequantize("sum_q", "sum"),
    ]
    constants = [
        helper.make_tensor("scale", TensorProto.FLOAT, [], pack("<f", 1.0), raw=True),
        helper.make_tensor("zero", TensorProto.UINT8, [], b"\0", raw=True),
    ]
    graph = helper.make_graph(nodes, "phonehw_htp_add", [value("a"), value("b")], [value("sum")], constants)
    model = helper.make_model(graph, producer_name="phonehw", opset_imports=[helper.make_opsetid("", 13)], ir_version=8)
    onnx.checker.check_model(model, full_check=True)
    destination = Path(__file__).parent / "qnn-assets" / "phonehw_htp_add.onnx"
    destination.parent.mkdir(parents=True, exist_ok=True)
    onnx.save_model(model, destination)


if __name__ == "__main__":
    main()
