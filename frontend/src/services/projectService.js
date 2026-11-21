import api from "./api";


// ========================================
// GET USER PROJECTS
// ========================================

export const getProjects = async () => {

    const response =
        await api.get(
            "/api/v1/projects"
        );

    return response.data;
};


// ========================================
// ADD PROJECT
// ========================================

export const addProject = async (
    name,
    projectPath
) => {

    const response =
        await api.post(
            "/api/v1/projects",
            {
                name: name,
                projectPath: projectPath
            }
        );

    return response.data;
};


// ========================================
// GET ONE PROJECT
// ========================================

export const getProject = async (
    projectId
) => {

    const response =
        await api.get(
            `/api/v1/projects/${projectId}`
        );

    return response.data;
};