package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Set;

@Service
public class DependencyGraphService {

    private static final int DEFAULT_AUTONOMOUS_DEPTH = 5;

    private static final int MAX_DEPTH = 6;

    private static final int MAX_NODES = 100;

    private final ImportDependencyService importDependencyService;

    public DependencyGraphService(
            ImportDependencyService importDependencyService
    ) {

        this.importDependencyService =
                importDependencyService;
    }


    // =========================================================
    // TRACE DEPENDENCY GRAPH
    // =========================================================

    public DependencyGraphResult trace(
            String projectPath,
            String targetFile,
            int maxDepth
    ) {

        if (
                projectPath == null
                        || projectPath.isBlank()
        ) {

            return new DependencyGraphResult(
                    targetFile,
                    0,
                    new ArrayList<>()
            );
        }


        if (
                targetFile == null
                        || targetFile.isBlank()
        ) {

            return new DependencyGraphResult(
                    targetFile,
                    0,
                    new ArrayList<>()
            );
        }


        if (maxDepth < 1) {

            maxDepth = 1;
        }


        if (maxDepth > MAX_DEPTH) {

            maxDepth = MAX_DEPTH;
        }


        List<DependencyNode> nodes =
                new ArrayList<>();


        Set<String> visited =
                new HashSet<>();


        Queue<GraphVisit> queue =
                new ArrayDeque<>();


        queue.offer(
                new GraphVisit(
                        targetFile,
                        0,
                        "ROOT"
                )
        );


        visited.add(
                targetFile
        );


        while (
                !queue.isEmpty()
                        && nodes.size() < MAX_NODES
        ) {

            GraphVisit visit =
                    queue.poll();


            if (
                    visit.file == null
                            || visit.file.isBlank()
            ) {

                continue;
            }


            if (
                    visit.depth > maxDepth
            ) {

                continue;
            }


            ImportDependencyService.DependencyResult result;


            try {

                result =
                        importDependencyService.findDependencies(
                                projectPath,
                                visit.file
                        );

            } catch (Exception error) {

                System.out.println(
                        "DEPENDENCY GRAPH FAILED = "
                                + visit.file
                                + " | "
                                + error.getMessage()
                );

                continue;
            }


            if (result == null) {

                continue;
            }


            List<String> imports =
                    result.getImports() == null
                            ? new ArrayList<>()
                            : new ArrayList<>(
                            result.getImports()
                    );


            List<String> importedBy =
                    result.getImportedBy() == null
                            ? new ArrayList<>()
                            : new ArrayList<>(
                            result.getImportedBy()
                    );


            DependencyNode node =
                    new DependencyNode(
                            visit.file,
                            visit.depth,
                            visit.relationship,
                            imports,
                            importedBy
                    );


            nodes.add(
                    node
            );


            System.out.println(
                    "DEPENDENCY GRAPH NODE = "
                            + visit.file
                            + " | DEPTH = "
                            + visit.depth
                            + " | RELATIONSHIP = "
                            + visit.relationship
            );


            System.out.println(
                    "DEPENDENCY GRAPH IMPORTS = "
                            + imports
            );


            System.out.println(
                    "DEPENDENCY GRAPH IMPORTED BY = "
                            + importedBy
            );


            if (
                    visit.depth >= maxDepth
            ) {

                continue;
            }


            // =====================================================
            // FORWARD DEPENDENCIES
            //
            // Queue ALL direct imports first.
            // This guarantees direct dependencies get their
            // shortest depth before deeper reverse traversal.
            // =====================================================

            for (
                    String dependency
                    : imports
            ) {

                if (
                        nodes.size()
                                + queue.size()
                                >= MAX_NODES
                ) {

                    break;
                }


                if (
                        dependency == null
                                || dependency.isBlank()
                ) {

                    continue;
                }


                if (
                        visited.contains(
                                dependency
                        )
                ) {

                    continue;
                }


                visited.add(
                        dependency
                );


                queue.offer(
                        new GraphVisit(
                                dependency,
                                visit.depth + 1,
                                "IMPORT"
                        )
                );
            }


            // =====================================================
            // REVERSE DEPENDENCIES
            // =====================================================

            for (
                    String parent
                    : importedBy
            ) {

                if (
                        nodes.size()
                                + queue.size()
                                >= MAX_NODES
                ) {

                    break;
                }


                if (
                        parent == null
                                || parent.isBlank()
                ) {

                    continue;
                }


                if (
                        visited.contains(
                                parent
                        )
                ) {

                    continue;
                }


                visited.add(
                        parent
                );


                queue.offer(
                        new GraphVisit(
                                parent,
                                visit.depth + 1,
                                "IMPORTED_BY"
                        )
                );
            }
        }


        return new DependencyGraphResult(
                targetFile,
                maxDepth,
                nodes
        );
    }


    // =========================================================
    // AUTONOMOUS PROJECT TRACE
    // =========================================================

    public DependencyGraphResult traceAutonomous(
            String projectPath,
            String targetFile
    ) {

        return trace(
                projectPath,
                targetFile,
                DEFAULT_AUTONOMOUS_DEPTH
        );
    }


    // =========================================================
    // GRAPH QUEUE ITEM
    // =========================================================

    private static class GraphVisit {

        private final String file;

        private final int depth;

        private final String relationship;


        private GraphVisit(
                String file,
                int depth,
                String relationship
        ) {

            this.file =
                    file;

            this.depth =
                    depth;

            this.relationship =
                    relationship;
        }
    }


    // =========================================================
    // RESULT
    // =========================================================

    public static class DependencyGraphResult {

        private final String rootFile;

        private final int depth;

        private final List<DependencyNode> nodes;


        public DependencyGraphResult(
                String rootFile,
                int depth,
                List<DependencyNode> nodes
        ) {

            this.rootFile =
                    rootFile;

            this.depth =
                    depth;

            this.nodes =
                    nodes;
        }


        public String getRootFile() {

            return rootFile;
        }


        public int getDepth() {

            return depth;
        }


        public List<DependencyNode> getNodes() {

            return nodes;
        }
    }


    // =========================================================
    // DEPENDENCY NODE
    // =========================================================

    public static class DependencyNode {

        private final String file;

        private final int depth;

        private final String relationship;

        private final List<String> imports;

        private final List<String> importedBy;


        public DependencyNode(
                String file,
                int depth,
                String relationship,
                List<String> imports,
                List<String> importedBy
        ) {

            this.file =
                    file;

            this.depth =
                    depth;

            this.relationship =
                    relationship;

            this.imports =
                    imports;

            this.importedBy =
                    importedBy;
        }


        public String getFile() {

            return file;
        }


        public int getDepth() {

            return depth;
        }


        public String getRelationship() {

            return relationship;
        }


        public List<String> getImports() {

            return imports;
        }


        public List<String> getImportedBy() {

            return importedBy;
        }
    }
}