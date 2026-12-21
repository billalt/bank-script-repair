import unittest

from parser_fixture import equivalence, shape_signature, Body


class ParserFixtureTest(unittest.TestCase):
    baseline = ('<body><ul id="legacy"><li class="item"><span>12.50</span>'
                '<a href="/items/first">Activity</a></li></ul></body>')
    replacement = baseline.replace('id="legacy"', 'id="replacement"')

    def test_complete_compatible_inputs(self):
        proof = equivalence(self.baseline, self.replacement)
        self.assertEqual(("ul", "legacy", "replacement"), (proof["tag"], proof["oldId"], proof["newId"]))
        self.assertEqual(shape_signature(Body(self.baseline).tokens), shape_signature(Body(self.replacement).tokens))

    def test_unobserved_text_links_and_attributes_must_match_in_trusted_replay(self):
        for changed in (self.replacement.replace("12.50", "12.51"),
                        self.replacement.replace("/items/first", "https://outside.example/items/first"),
                        self.replacement.replace('href="/items/first"', ""),
                        self.replacement.replace('class="item"', 'class="other"'),
                        self.replacement.replace("</ul>", "</ul><ul id=\"replacement\"></ul>")):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                equivalence(self.baseline, changed)


if __name__ == "__main__":
    unittest.main()
